package io.github.patelanuj7.keyvaluestore.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.patelanuj7.keyvaluestore.client.KvClient;
import io.github.patelanuj7.keyvaluestore.store.DurableKvStore;
import io.github.patelanuj7.keyvaluestore.store.StoreOptions;
import io.github.patelanuj7.keyvaluestore.testing.TestDir;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class KvServerTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(10);

  @TestDir Path dir;
  private DurableKvStore store;
  private KvServer server;

  private KvServer start(ServerConfig config) throws Exception {
    store = DurableKvStore.open(dir, StoreOptions.defaults());
    server = KvServer.start(store, config.withPort(0));
    return server;
  }

  @AfterEach
  void stop() {
    if (server != null) {
      server.close();
    }
    if (store != null) {
      store.close();
    }
  }

  private KvClient client() throws Exception {
    return KvClient.connect("127.0.0.1", server.port(), TIMEOUT);
  }

  @Test
  void servesEveryCommand() throws Exception {
    start(ServerConfig.defaults());
    try (KvClient c = client()) {
      c.ping();
      assertThat(c.get("k")).isEmpty();
      c.set("k", "hello world  with spaces");
      assertThat(c.get("k")).contains("hello world  with spaces");
      c.set("empty", "");
      assertThat(c.get("empty")).contains("");
      assertThat(c.delete("k")).isTrue();
      assertThat(c.delete("k")).isFalse();
      assertThat(c.stats()).contains("keys=1").contains("seq=3").contains("connections=1");
      assertThat(c.call("QUIT")).isEqualTo("BYE");
      assertThatThrownBy(() -> c.call("PING")).isInstanceOf(java.io.IOException.class);
    }
  }

  @Test
  void malformedRequestsGetAnErrorAndTheConnectionStaysUsable() throws Exception {
    start(ServerConfig.defaults());
    try (KvClient c = client()) {
      assertThat(c.call("FLY away")).startsWith("ERR unknown command");
      assertThat(c.call("GET")).startsWith("ERR usage");
      assertThat(c.call("")).isEqualTo("ERR empty command");
      assertThat(c.call("SET k " + "x".repeat(64 * 1024 + 1))).startsWith("ERR value is");
      c.ping();
    }
  }

  @Test
  void invalidUtf8GetsAnErrorAndTheConnectionStaysUsable() throws Exception {
    start(ServerConfig.defaults());
    try (Socket s = new Socket("127.0.0.1", server.port())) {
      s.setSoTimeout(5_000);
      OutputStream out = s.getOutputStream();
      BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), UTF_8));
      out.write(new byte[] {'G', 'E', 'T', ' ', (byte) 0xFF, '\n'});
      out.write("PING\r\n".getBytes(UTF_8));
      out.flush();
      assertThat(in.readLine()).isEqualTo("ERR request is not valid UTF-8");
      assertThat(in.readLine()).isEqualTo("PONG");
    }
  }

  @Test
  void oversizedLineIsRejectedAndTheConnectionClosed() throws Exception {
    start(ServerConfig.defaults().withMaxLineBytes(1024));
    try (Socket s = new Socket("127.0.0.1", server.port())) {
      s.setSoTimeout(5_000);
      OutputStream out = s.getOutputStream();
      out.write(("SET k " + "x".repeat(5_000) + "\n").getBytes(UTF_8));
      out.flush();
      BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), UTF_8));
      assertThat(in.readLine()).isEqualTo("ERR line too long (max 1024 bytes)");
      assertThat(in.readLine()).isNull();
    }
    try (KvClient c = client()) {
      c.ping(); // the server is unaffected
    }
  }

  @Test
  void idleConnectionsAreClosed() throws Exception {
    start(ServerConfig.defaults().withIdleTimeout(Duration.ofMillis(200)));
    try (Socket s = new Socket("127.0.0.1", server.port())) {
      s.setSoTimeout(5_000);
      BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), UTF_8));
      assertThat(in.readLine()).isEqualTo("ERR idle timeout");
      assertThat(in.readLine()).isNull();
    }
  }

  @Test
  void rejectsConnectionsWhenEveryWorkerIsBusy() throws Exception {
    start(ServerConfig.defaults().withThreads(2).withQueueCapacity(0));
    try (KvClient a = client();
        KvClient b = client()) {
      a.ping();
      b.ping(); // both workers are now serving a connection
      try (Socket s = new Socket("127.0.0.1", server.port())) {
        s.setSoTimeout(5_000);
        BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), UTF_8));
        assertThat(in.readLine()).isEqualTo("ERR server busy");
        assertThat(in.readLine()).isNull();
      }
      assertThat(a.stats()).contains("rejected=1");
    }
    // Once the busy connections leave, new ones are served again.
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (true) {
      try (KvClient c = client()) {
        c.ping();
        break;
      } catch (java.io.IOException e) {
        if (System.nanoTime() > deadline) {
          throw e;
        }
        Thread.sleep(20);
      }
    }
  }

  @Test
  void manyConcurrentClientsOnDisjointAndOverlappingKeys() throws Exception {
    start(ServerConfig.defaults().withThreads(32));
    int clients = 16;
    int ops = 300;
    Map<String, String> lastAckedDisjoint = new ConcurrentHashMap<>();
    ExecutorService pool = Executors.newFixedThreadPool(clients);
    List<Future<?>> futures = new ArrayList<>();
    for (int id = 0; id < clients; id++) {
      int me = id;
      futures.add(
          pool.submit(
              () -> {
                try (KvClient c = client()) {
                  for (int i = 0; i < ops; i++) {
                    String own = "c" + me + ":" + (i % 10);
                    String value = "c" + me + "-" + i;
                    c.set(own, value);
                    lastAckedDisjoint.put(own, value);
                    assertThat(c.get(own)).contains(value);
                    c.set("shared:" + (i % 5), value);
                    c.get("shared:" + (i % 5)).ifPresent(v -> assertThat(v).startsWith("c"));
                  }
                }
                return null;
              }));
    }
    for (Future<?> f : futures) {
      f.get(60, TimeUnit.SECONDS);
    }
    pool.shutdown();
    for (Map.Entry<String, String> e : lastAckedDisjoint.entrySet()) {
      assertThat(new String(store.get(e.getKey()).orElseThrow(), UTF_8)).isEqualTo(e.getValue());
    }
    for (int k = 0; k < 5; k++) {
      assertThat(new String(store.get("shared:" + k).orElseThrow(), UTF_8)).matches("c\\d+-\\d+");
    }
  }

  @Test
  void gracefulShutdownClosesIdleClientsAndKeepsEveryAcknowledgedWrite() throws Exception {
    start(ServerConfig.defaults().withShutdownGrace(Duration.ofSeconds(5)));
    Map<String, String> acked = new ConcurrentHashMap<>();
    AtomicBoolean writerStopped = new AtomicBoolean();
    AtomicLong writes = new AtomicLong();
    Thread writer =
        Thread.ofPlatform()
            .start(
                () -> {
                  try (KvClient c = client()) {
                    for (int i = 0; ; i++) {
                      c.set("w" + (i % 50), "v" + i);
                      acked.put("w" + (i % 50), "v" + i);
                      writes.incrementAndGet();
                    }
                  } catch (Exception e) {
                    writerStopped.set(true);
                  }
                });
    try (KvClient idle = client()) {
      idle.ping();
      while (writes.get() < 50) {
        Thread.sleep(5);
      }
      long started = System.nanoTime();
      server.close();
      assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(4));
      assertThatThrownBy(idle::ping).isInstanceOf(java.io.IOException.class);
    }
    writer.join(5_000);
    assertThat(writerStopped).isTrue();

    store.close();
    try (DurableKvStore reopened = DurableKvStore.open(dir, StoreOptions.defaults())) {
      acked.forEach(
          (k, v) -> assertThat(new String(reopened.get(k).orElseThrow(), UTF_8)).isEqualTo(v));
    }
  }
}
