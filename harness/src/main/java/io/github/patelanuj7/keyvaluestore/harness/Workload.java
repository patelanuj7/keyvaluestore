package io.github.patelanuj7.keyvaluestore.harness;

import io.github.patelanuj7.keyvaluestore.client.KvClient;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Client threads that hammer the server with a mix of {@code SET}, {@code DEL} and {@code GET} on a
 * shared key space (so clients overlap on keys), recording every write in the {@link History}. They
 * run until the server dies under them.
 */
final class Workload {

  private final History history;
  private final int iteration;
  private final int clients;
  private final List<String> keys;
  private final long seed;
  private final AtomicBoolean stop = new AtomicBoolean();
  private final AtomicLong reads = new AtomicLong();
  private final List<String> readAnomalies = new ArrayList<>();
  private final List<Thread> threads = new ArrayList<>();

  Workload(History history, int iteration, int clients, List<String> keys, long seed) {
    this.history = history;
    this.iteration = iteration;
    this.clients = clients;
    this.keys = keys;
    this.seed = seed;
  }

  void start(int port) {
    for (int c = 0; c < clients; c++) {
      int client = c;
      Thread t = new Thread(() -> run(port, client), "harness-client-" + c);
      t.setDaemon(true);
      threads.add(t);
      t.start();
    }
  }

  /** Waits for every client to stop; call after the server was killed. */
  void awaitStopped() throws InterruptedException {
    stop.set(true);
    for (Thread t : threads) {
      t.join(30_000);
      if (t.isAlive()) {
        throw new IllegalStateException(t.getName() + " did not stop after the kill");
      }
    }
  }

  long reads() {
    return reads.get();
  }

  synchronized List<String> readAnomalies() {
    return List.copyOf(readAnomalies);
  }

  private void run(int port, int client) {
    SplittableRandom random = new SplittableRandom(seed * 31 + client);
    long n = 0;
    try (KvClient kv = KvClient.connect("127.0.0.1", port, Duration.ofSeconds(30))) {
      while (!stop.get()) {
        String key = keys.get(random.nextInt(keys.size()));
        int dice = random.nextInt(100);
        if (dice < 55) {
          String id = ValueCodec.opId(iteration, client, n++);
          History.Op op = history.begin(id, key, History.Kind.SET, System.nanoTime());
          try {
            kv.set(key, ValueCodec.encode(key, id));
            op.respondedAt = System.nanoTime();
            op.status = History.Status.ACKED;
          } catch (KvClient.ServerErrorException e) {
            op.status = History.Status.FAILED;
          }
        } else if (dice < 70) {
          String id = ValueCodec.opId(iteration, client, n++);
          History.Op op = history.begin(id, key, History.Kind.DELETE, System.nanoTime());
          try {
            boolean deleted = kv.delete(key);
            op.respondedAt = System.nanoTime();
            op.status = deleted ? History.Status.ACKED : History.Status.NO_OP;
          } catch (KvClient.ServerErrorException e) {
            op.status = History.Status.FAILED;
          }
        } else {
          Optional<String> value = kv.get(key);
          reads.incrementAndGet();
          value.ifPresent(v -> observe(key, v));
        }
      }
    } catch (IOException e) {
      // Expected: the server was killed. The op being executed stays PENDING (in flight).
    }
  }

  /** A read proves the value's write took effect, so it must survive the crash too. */
  private void observe(String key, String value) {
    Optional<String> id = ValueCodec.decode(key, value);
    History.Op op = id.map(history::byId).orElse(null);
    if (op == null || !op.key.equals(key)) {
      synchronized (this) {
        readAnomalies.add("GET " + key + " returned a value nobody wrote: " + value);
      }
      return;
    }
    op.observedByRead = true;
  }
}
