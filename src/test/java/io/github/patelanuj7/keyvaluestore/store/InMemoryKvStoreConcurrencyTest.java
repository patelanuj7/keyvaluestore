package io.github.patelanuj7.keyvaluestore.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

class InMemoryKvStoreConcurrencyTest {

  private static final int THREADS = 16;
  private static final int OPS_PER_THREAD = 5_000;

  @Test
  void disjointKeysFromManyThreadsAreAllVisible() throws Exception {
    InMemoryKvStore store = new InMemoryKvStore();
    runConcurrently(
        thread -> {
          for (int i = 0; i < OPS_PER_THREAD; i++) {
            store.set("t" + thread + ":" + i, encode(thread, i));
          }
        });

    assertThat(store.size()).isEqualTo(THREADS * OPS_PER_THREAD);
    for (int t = 0; t < THREADS; t++) {
      for (int i = 0; i < OPS_PER_THREAD; i++) {
        assertThat(store.get("t" + t + ":" + i).orElseThrow()).isEqualTo(encode(t, i));
      }
    }
  }

  @Test
  void overlappingKeysNeverExposeTornOrForeignValues() throws Exception {
    InMemoryKvStore store = new InMemoryKvStore();
    int keys = 32;
    runConcurrently(
        thread -> {
          for (int i = 0; i < OPS_PER_THREAD; i++) {
            String key = "shared:" + (i % keys);
            switch (i % 3) {
              case 0 -> store.set(key, encode(thread, i));
              case 1 -> store.get(key).ifPresent(v -> assertWellFormed(key, v));
              default -> store.delete(key);
            }
          }
        });

    // Every surviving value must be one that some thread wrote to that very key.
    for (int k = 0; k < keys; k++) {
      String key = "shared:" + k;
      store.get(key).ifPresent(v -> assertWellFormed(key, v));
    }
  }

  private static void assertWellFormed(String key, byte[] value) {
    ByteBuffer buf = ByteBuffer.wrap(value);
    int thread = buf.getInt();
    int i = buf.getInt();
    assertThat(thread).isBetween(0, THREADS - 1);
    assertThat("shared:" + (i % 32)).isEqualTo(key);
  }

  private static byte[] encode(int thread, int i) {
    return ByteBuffer.allocate(8).putInt(thread).putInt(i).array();
  }

  private interface Worker {
    void run(int thread) throws Exception;
  }

  private static void runConcurrently(Worker worker) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<?>> futures = new ArrayList<>();
    for (int t = 0; t < THREADS; t++) {
      int thread = t;
      futures.add(
          pool.submit(
              () -> {
                start.await();
                worker.run(thread);
                return null;
              }));
    }
    start.countDown();
    try {
      for (Future<?> f : futures) {
        f.get(); // rethrows assertion failures from workers
      }
    } finally {
      pool.shutdownNow();
    }
  }
}
