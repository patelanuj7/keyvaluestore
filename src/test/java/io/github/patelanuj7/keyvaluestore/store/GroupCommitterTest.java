package io.github.patelanuj7.keyvaluestore.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class GroupCommitterTest {

  private static DurableKvStore.Write put(int i) {
    return new DurableKvStore.Put("k" + i, new byte[] {(byte) i});
  }

  @Test
  void writesThatQueueDuringACommitShareTheNextBatch() throws Exception {
    CountDownLatch firstCommitStarted = new CountDownLatch(1);
    CountDownLatch releaseFirstCommit = new CountDownLatch(1);
    List<Integer> batchSizes = new CopyOnWriteArrayList<>();
    GroupCommitter committer =
        new GroupCommitter(
            writes -> {
              batchSizes.add(writes.size());
              if (batchSizes.size() == 1) {
                firstCommitStarted.countDown();
                await(releaseFirstCommit);
              }
              boolean[] results = new boolean[writes.size()];
              java.util.Arrays.fill(results, true);
              return results;
            });
    ExecutorService pool = Executors.newFixedThreadPool(11);
    try {
      Future<Boolean> first = pool.submit(() -> committer.submit(put(0)));
      assertThat(firstCommitStarted.await(10, TimeUnit.SECONDS)).isTrue();
      // While the first "fsync" is in progress, ten more writes arrive.
      List<Future<Boolean>> rest = new ArrayList<>();
      for (int i = 1; i <= 10; i++) {
        int n = i;
        rest.add(pool.submit(() -> committer.submit(put(n))));
      }
      Thread.sleep(200); // let them reach the queue
      releaseFirstCommit.countDown();
      assertThat(first.get(10, TimeUnit.SECONDS)).isTrue();
      for (Future<Boolean> f : rest) {
        assertThat(f.get(10, TimeUnit.SECONDS)).isTrue();
      }
      assertThat(committer.writes()).isEqualTo(11);
      // The ten writes that queued up during the first commit go out together.
      assertThat(committer.batches()).isLessThan(11);
      assertThat(batchSizes.getFirst()).isEqualTo(1);
    } finally {
      pool.shutdownNow();
      committer.close();
    }
  }

  @Test
  void aFailedCommitFailsEveryWriteInTheBatch() throws Exception {
    GroupCommitter committer =
        new GroupCommitter(
            writes -> {
              throw new StorageException("disk on fire", null);
            });
    try {
      assertThatThrownBy(() -> committer.submit(put(1)))
          .isInstanceOf(StorageException.class)
          .hasMessageContaining("disk on fire");
    } finally {
      committer.close();
    }
  }

  @Test
  void closeCommitsQueuedWritesAndRejectsNewOnes() throws Exception {
    CountDownLatch inCommit = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    List<String> committed = new CopyOnWriteArrayList<>();
    GroupCommitter committer =
        new GroupCommitter(
            writes -> {
              inCommit.countDown();
              await(release);
              writes.forEach(w -> committed.add(w.key()));
              return new boolean[writes.size()];
            });
    ExecutorService pool = Executors.newFixedThreadPool(3);
    try {
      pool.submit(() -> committer.submit(put(1)));
      assertThat(inCommit.await(10, TimeUnit.SECONDS)).isTrue();
      Future<Boolean> queued = pool.submit(() -> committer.submit(put(2)));
      Thread.sleep(50); // let it reach the queue
      Future<?> closing = pool.submit(committer::close);
      Thread.sleep(50);
      release.countDown();
      closing.get(10, TimeUnit.SECONDS);
      queued.get(10, TimeUnit.SECONDS);
      assertThat(committed).containsExactly("k1", "k2");
      assertThatThrownBy(() -> committer.submit(put(3))).isInstanceOf(IllegalStateException.class);
    } finally {
      pool.shutdownNow();
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
