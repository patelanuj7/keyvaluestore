package io.github.patelanuj7.keyvaluestore.bench;

import io.github.patelanuj7.keyvaluestore.client.KvClient;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import org.HdrHistogram.Histogram;
import org.HdrHistogram.Recorder;

/**
 * Load generator for the key-value server: persistent connections, a configurable read/write mix,
 * uniform or Zipfian keys, and per-operation latency in HdrHistogram.
 *
 * <h2>Coordinated omission</h2>
 *
 * <p>A closed-loop client (send, wait, send) slows down when the server does, so it simply stops
 * sending requests during a stall and never measures the latency the missing requests would have
 * seen. With {@code --rate}, each client instead follows a fixed schedule of <em>intended</em>
 * start times and measures latency from the intended start, not from when the request was actually
 * sent. A 200 ms stall then shows up as 200 ms of queued requests with latencies from 200 ms down
 * to 0, which is what users of a real service would see. Without {@code --rate} the generator runs
 * closed-loop to find maximum throughput, and its latencies are service times.
 */
public final class LoadGenerator {

  private static final String USAGE =
      """
      usage: load-generator [options]
        --host H / --port N         server to load (default 127.0.0.1:7379)
        --spawn-server              start a fresh server in a child JVM instead
        --data-dir PATH             data directory for --spawn-server (default build/bench-data)
        --server-arg ARG            extra flag for the spawned server, repeatable
        --clients N                 connections, one thread each (default 8)
        --duration-s N              measured seconds (default 30)
        --warmup-s N                unmeasured seconds first (default 5)
        --read-ratio R              fraction of GETs, 0..1 (default 0.95)
        --keys N                    key space (default 100000)
        --value-size N              bytes per value (default 100)
        --distribution D            uniform | zipfian (default uniform)
        --rate N                    target total ops/s, fixed-rate with intended start times;
                                    0 = closed loop at maximum speed (default 0)
        --preload                   SET every key once before the run
        --label TEXT                name for the CSV row
        --csv PATH                  append a summary row here
        --timeline-csv PATH         write per-second throughput and latency here
      """;

  private final Map<String, String> opts;
  private final List<String> serverArgs;

  private LoadGenerator(Map<String, String> opts, List<String> serverArgs) {
    this.opts = opts;
    this.serverArgs = serverArgs;
  }

  public static void main(String[] args) throws Exception {
    Map<String, String> opts = new HashMap<>();
    List<String> serverArgs = new ArrayList<>();
    try {
      List<String> list = Arrays.asList(args);
      for (int i = 0; i < list.size(); i++) {
        String arg = list.get(i);
        if (!arg.startsWith("--")) {
          throw new IllegalArgumentException("unexpected argument " + arg);
        }
        String name = arg.substring(2);
        if (name.equals("spawn-server") || name.equals("preload")) {
          opts.put(name, "true");
        } else if (i + 1 < list.size()) {
          String value = list.get(++i);
          if (name.equals("server-arg")) {
            serverArgs.add(value);
          } else {
            opts.put(name, value);
          }
        } else {
          throw new IllegalArgumentException(arg + " needs a value");
        }
      }
    } catch (IllegalArgumentException e) {
      System.err.println("error: " + e.getMessage());
      System.err.print(USAGE);
      System.exit(2);
    }
    new LoadGenerator(opts, serverArgs).run();
  }

  private String opt(String name, String fallback) {
    return opts.getOrDefault(name, fallback);
  }

  private void run() throws Exception {
    if (opts.containsKey("spawn-server")) {
      Path dataDir = Path.of(opt("data-dir", "build/bench-data")).toAbsolutePath();
      deleteRecursively(dataDir);
      Files.createDirectories(dataDir);
      Path log = dataDir.resolveSibling(dataDir.getFileName() + "-server.log");
      List<String> args = new ArrayList<>(serverArgs);
      // Room for every load connection plus the stats connection.
      args.add("--threads=" + (Integer.parseInt(opt("clients", "8")) + 4));
      try (ServerLauncher server = ServerLauncher.start(dataDir, args, log)) {
        runAgainst("127.0.0.1", server.port());
      }
    } else {
      runAgainst(opt("host", "127.0.0.1"), Integer.parseInt(opt("port", "7379")));
    }
  }

  private void runAgainst(String host, int port) throws Exception {
    int clients = Integer.parseInt(opt("clients", "8"));
    Duration duration = Duration.ofSeconds(Long.parseLong(opt("duration-s", "30")));
    Duration warmup = Duration.ofSeconds(Long.parseLong(opt("warmup-s", "5")));
    double readRatio = Double.parseDouble(opt("read-ratio", "0.95"));
    int keys = Integer.parseInt(opt("keys", "100000"));
    int valueSize = Integer.parseInt(opt("value-size", "100"));
    String distribution = opt("distribution", "uniform");
    double rate = Double.parseDouble(opt("rate", "0"));
    String label = opt("label", "run");
    ZipfianGenerator zipf =
        distribution.equals("zipfian")
            ? new ZipfianGenerator(keys, ZipfianGenerator.DEFAULT_THETA)
            : null;
    if (zipf == null && !distribution.equals("uniform")) {
      throw new IllegalArgumentException("unknown distribution " + distribution);
    }
    String value = "v".repeat(valueSize);

    if (opts.containsKey("preload")) {
      preload(host, port, clients, keys, value);
    }
    try (KvClient statsClient = KvClient.connect(host, port, Duration.ofSeconds(30))) {
      measure(
          host,
          port,
          statsClient,
          clients,
          duration,
          warmup,
          readRatio,
          keys,
          valueSize,
          distribution,
          rate,
          label,
          zipf,
          value);
    }
  }

  private void measure(
      String host,
      int port,
      KvClient statsClient,
      int clients,
      Duration duration,
      Duration warmup,
      double readRatio,
      int keys,
      int valueSize,
      String distribution,
      double rate,
      String label,
      ZipfianGenerator zipf,
      String value)
      throws Exception {
    String statsBefore = statsClient.stats();

    Recorder recorder = new Recorder(3);
    AtomicBoolean stop = new AtomicBoolean();
    AtomicLong errors = new AtomicLong();
    CountDownLatch done = new CountDownLatch(clients);
    long start = System.nanoTime();
    long intervalNanos = rate > 0 ? (long) (1e9 * clients / rate) : 0;
    for (int c = 0; c < clients; c++) {
      int id = c;
      Thread t =
          new Thread(
              () -> {
                try {
                  clientLoop(
                      host,
                      port,
                      id,
                      start + id * (intervalNanos / Math.max(1, clients)),
                      intervalNanos,
                      readRatio,
                      keys,
                      zipf,
                      value,
                      recorder,
                      stop,
                      errors);
                } finally {
                  done.countDown();
                }
              },
              "load-" + c);
      t.setDaemon(true);
      t.start();
    }

    Histogram total = new Histogram(3);
    Histogram interval = null;
    List<String> timeline = new ArrayList<>();
    timeline.add("second,ops,p50_us,p99_us,p999_us,max_us,snapshots");
    long warmupEnd = start + warmup.toNanos();
    long end = warmupEnd + duration.toNanos();
    long next = start + 1_000_000_000L;
    int second = 0;
    while (System.nanoTime() < end) {
      LockSupport.parkNanos(Math.max(0, next - System.nanoTime()));
      next += 1_000_000_000L;
      second++;
      interval = recorder.getIntervalHistogram(interval);
      if (System.nanoTime() > warmupEnd + 100_000_000L) {
        total.add(interval);
        timeline.add(
            "%d,%d,%d,%d,%d,%d,%s"
                .formatted(
                    second,
                    interval.getTotalCount(),
                    interval.getValueAtPercentile(50),
                    interval.getValueAtPercentile(99),
                    interval.getValueAtPercentile(99.9),
                    interval.getMaxValue(),
                    statsField(statsClient.stats(), "snapshots")));
      }
    }
    stop.set(true);
    done.await();
    String statsAfter = statsClient.stats();

    double seconds = (double) (timeline.size() - 1);
    double opsPerSec = total.getTotalCount() / Math.max(1, seconds);
    long snapshots =
        Long.parseLong(statsField(statsAfter, "snapshots"))
            - Long.parseLong(statsField(statsBefore, "snapshots"));
    String summary =
        String.format(
            Locale.ROOT,
            "%s: %d clients, %.0f%% reads, %s keys, %.0f ops/s%s | p50 %d us, p99 %d us, p99.9 %d"
                + " us, max %d us | %d errors, %d snapshots during the run",
            label,
            clients,
            readRatio * 100,
            distribution,
            opsPerSec,
            rate > 0 ? " (target " + (long) rate + ")" : "",
            total.getValueAtPercentile(50),
            total.getValueAtPercentile(99),
            total.getValueAtPercentile(99.9),
            total.getMaxValue(),
            errors.get(),
            snapshots);
    System.out.println(summary);
    String writesPerSync = writesPerSync(statsBefore, statsAfter);
    if (writesPerSync != null) {
      System.out.println("  " + writesPerSync);
    }

    String csv = opts.get("csv");
    if (csv != null) {
      Path path = Path.of(csv);
      if (path.getParent() != null) {
        Files.createDirectories(path.getParent());
      }
      if (!Files.exists(path)) {
        Files.writeString(
            path,
            "label,clients,read_ratio,distribution,keys,value_size,target_rate,seconds,ops,"
                + "ops_per_sec,p50_us,p99_us,p999_us,max_us,errors,snapshots,server_args\n");
      }
      Files.writeString(
          path,
          String.format(
              Locale.ROOT,
              "%s,%d,%.2f,%s,%d,%d,%.0f,%.0f,%d,%.0f,%d,%d,%d,%d,%d,%d,\"%s\"%n",
              label,
              clients,
              readRatio,
              distribution,
              keys,
              valueSize,
              rate,
              seconds,
              total.getTotalCount(),
              opsPerSec,
              total.getValueAtPercentile(50),
              total.getValueAtPercentile(99),
              total.getValueAtPercentile(99.9),
              total.getMaxValue(),
              errors.get(),
              snapshots,
              String.join(" ", serverArgs)),
          StandardOpenOption.APPEND);
    }
    String timelineCsv = opts.get("timeline-csv");
    if (timelineCsv != null) {
      Path path = Path.of(timelineCsv);
      if (path.getParent() != null) {
        Files.createDirectories(path.getParent());
      }
      Files.write(path, timeline);
    }
  }

  private static void clientLoop(
      String host,
      int port,
      int id,
      long firstIntended,
      long intervalNanos,
      double readRatio,
      int keys,
      ZipfianGenerator zipf,
      String value,
      Recorder recorder,
      AtomicBoolean stop,
      AtomicLong errors) {
    SplittableRandom random = new SplittableRandom(id * 7919L + 17);
    try (KvClient kv = KvClient.connect(host, port, Duration.ofSeconds(60))) {
      long intended = firstIntended;
      while (!stop.get()) {
        long begin;
        if (intervalNanos > 0) {
          waitUntil(intended);
          begin = intended; // latency is measured from when the request SHOULD have started
          intended += intervalNanos;
        } else {
          begin = System.nanoTime();
        }
        long k = zipf != null ? zipf.next(random) : random.nextInt(keys);
        String key = "key" + k;
        try {
          if (random.nextDouble() < readRatio) {
            kv.get(key);
          } else {
            kv.set(key, value);
          }
        } catch (KvClient.ServerErrorException e) {
          errors.incrementAndGet();
        }
        recorder.recordValue(Math.max(1, (System.nanoTime() - begin) / 1_000));
      }
    } catch (IOException e) {
      if (!stop.get()) {
        errors.incrementAndGet();
        System.err.println("client " + id + " failed: " + e);
      }
    }
  }

  /**
   * Waits until {@code deadline} (a {@link System#nanoTime} value). Parks for the bulk of a long
   * wait but spins for the last {@value #SPIN_NANOS} ns: on Windows a park sleeps for at least one
   * ~15.6 ms timer tick, so parking for sub-millisecond gaps would turn a fixed rate into 16 ms
   * bursts and add up to 16 ms of fake latency. Spinning costs one core per client thread.
   */
  private static void waitUntil(long deadline) {
    while (true) {
      long remaining = deadline - System.nanoTime();
      if (remaining <= 0) {
        return;
      }
      if (remaining > SPIN_NANOS) {
        LockSupport.parkNanos(remaining - SPIN_NANOS);
      } else {
        Thread.onSpinWait();
      }
    }
  }

  private static final long SPIN_NANOS = 20_000_000L;

  private static void preload(String host, int port, int clients, int keys, String value)
      throws Exception {
    List<Thread> threads = new ArrayList<>();
    for (int c = 0; c < clients; c++) {
      int id = c;
      Thread t =
          Thread.ofPlatform()
              .start(
                  () -> {
                    try (KvClient kv = KvClient.connect(host, port, Duration.ofSeconds(60))) {
                      for (int k = id; k < keys; k += clients) {
                        kv.set("key" + k, value);
                      }
                    } catch (IOException e) {
                      throw new IllegalStateException(e);
                    }
                  });
      threads.add(t);
    }
    for (Thread t : threads) {
      t.join();
    }
  }

  /** Mean writes per WAL fsync over the run, from the server's seq and wal_syncs counters. */
  static String writesPerSync(String before, String after) {
    try {
      long writes =
          Long.parseLong(statsField(after, "seq")) - Long.parseLong(statsField(before, "seq"));
      long syncs =
          Long.parseLong(statsField(after, "wal_syncs"))
              - Long.parseLong(statsField(before, "wal_syncs"));
      if (syncs == 0) {
        return writes == 0 ? null : "%d writes, no fsyncs".formatted(writes);
      }
      return String.format(
          Locale.ROOT,
          "%d writes, %d fsyncs: %.1f writes per fsync",
          writes,
          syncs,
          (double) writes / syncs);
    } catch (NumberFormatException e) {
      return null; // a server without wal_syncs
    }
  }

  static String statsField(String stats, String name) {
    for (String field : stats.split(" ")) {
      if (field.startsWith(name + "=")) {
        return field.substring(name.length() + 1);
      }
    }
    return "?";
  }

  private static void deleteRecursively(Path dir) throws IOException {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
