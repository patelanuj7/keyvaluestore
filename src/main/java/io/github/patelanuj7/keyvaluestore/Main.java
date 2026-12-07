package io.github.patelanuj7.keyvaluestore;

import io.github.patelanuj7.keyvaluestore.server.KvServer;
import io.github.patelanuj7.keyvaluestore.server.ServerConfig;
import io.github.patelanuj7.keyvaluestore.store.DurableKvStore;
import io.github.patelanuj7.keyvaluestore.store.FsyncMode;
import io.github.patelanuj7.keyvaluestore.store.StoreOptions;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

/**
 * Command-line entry point: opens the store, starts the server and shuts both down gracefully on
 * SIGTERM or Ctrl-C.
 *
 * <p>Prints {@code READY port=<port>} on standard output once the server accepts connections, so
 * scripts (and the crash harness) can wait for it and learn the port when {@code --port=0}.
 */
public final class Main {

  private static final String USAGE =
      """
      usage: keyvaluestore [options]
        --port=N                      TCP port (default 7379, 0 = pick a free port)
        --data-dir=PATH               data directory (default ./data)
        --threads=N                   worker threads = max concurrent connections (default 64)
        --queue=N                     connections that may wait for a worker (default 0)
        --idle-timeout-ms=N           close connections idle this long (default 300000)
        --fsync=always|never          fsync each write (default always; never = benchmarks only)
        --snapshot-threshold-bytes=N  WAL growth that triggers a snapshot (default 67108864, 0 = off)
        --wal-segment-bytes=N         WAL segment size (default 67108864)
        --unsafe-buffered-wal         DELIBERATELY BROKEN: ack writes before they reach the WAL.
                                      Only for showing that the crash harness catches lost writes.
      """;

  private Main() {}

  public static void main(String[] args) throws Exception {
    Map<String, String> flags;
    try {
      flags = parseFlags(args);
    } catch (IllegalArgumentException e) {
      System.err.println("error: " + e.getMessage());
      System.err.print(USAGE);
      System.exit(2);
      return;
    }
    if (flags.containsKey("help")) {
      System.out.print(USAGE);
      return;
    }

    Path dataDir = Path.of(flags.getOrDefault("data-dir", "data"));
    FsyncMode fsync = FsyncMode.parse(flags.getOrDefault("fsync", "always"));
    StoreOptions options =
        StoreOptions.builder()
            .fsyncMode(fsync)
            .snapshotThresholdBytes(
                longFlag(
                    flags,
                    "snapshot-threshold-bytes",
                    StoreOptions.DEFAULT_SNAPSHOT_THRESHOLD_BYTES))
            .walSegmentBytes(
                longFlag(flags, "wal-segment-bytes", StoreOptions.DEFAULT_WAL_SEGMENT_BYTES))
            .unsafeBufferedWal(flags.containsKey("unsafe-buffered-wal"))
            .build();
    ServerConfig config =
        ServerConfig.defaults()
            .withPort((int) longFlag(flags, "port", ServerConfig.DEFAULT_PORT))
            .withThreads((int) longFlag(flags, "threads", 64))
            .withQueueCapacity((int) longFlag(flags, "queue", 0))
            .withIdleTimeout(Duration.ofMillis(longFlag(flags, "idle-timeout-ms", 300_000)));

    if (fsync != FsyncMode.ALWAYS) {
      System.err.println(
          "WARNING: --fsync="
              + fsync.name().toLowerCase(java.util.Locale.ROOT)
              + " acknowledges writes before they are on disk. A power loss or OS crash WILL lose"
              + " acknowledged writes. Use this for benchmarks only.");
    }

    if (options.unsafeBufferedWal()) {
      System.err.println(
          "WARNING: --unsafe-buffered-wal is DELIBERATELY BROKEN and loses acknowledged writes on"
              + " any crash. It exists only to prove the crash harness detects lost writes.");
    }

    DurableKvStore store = DurableKvStore.open(dataDir, options);
    KvServer server = KvServer.start(store, config);

    CountDownLatch stopped = new CountDownLatch(1);
    Runtime.getRuntime()
        .addShutdownHook(
            new Thread(
                () -> {
                  server.close();
                  store.close(); // final fsync of the WAL
                  System.err.println("shut down cleanly");
                  stopped.countDown();
                  // A JVM ended by SIGTERM reports exit status 143 even when every hook succeeds.
                  // The shutdown was clean, so say so.
                  Runtime.getRuntime().halt(0);
                },
                "kv-shutdown"));

    System.out.println("READY port=" + server.port());
    System.out.flush();
    stopped.await();
  }

  static Map<String, String> parseFlags(String[] args) {
    Map<String, String> flags = new LinkedHashMap<>();
    for (String arg : args) {
      if (!arg.startsWith("--")) {
        throw new IllegalArgumentException("unexpected argument '" + arg + "'");
      }
      int eq = arg.indexOf('=');
      String name = eq < 0 ? arg.substring(2) : arg.substring(2, eq);
      String value = eq < 0 ? "" : arg.substring(eq + 1);
      flags.put(name, value);
    }
    for (String name : flags.keySet()) {
      if (!java.util.Set.of(
              "help",
              "port",
              "data-dir",
              "threads",
              "queue",
              "idle-timeout-ms",
              "fsync",
              "snapshot-threshold-bytes",
              "wal-segment-bytes",
              "unsafe-buffered-wal")
          .contains(name)) {
        throw new IllegalArgumentException("unknown option --" + name);
      }
    }
    return flags;
  }

  private static long longFlag(Map<String, String> flags, String name, long fallback) {
    String value = flags.get(name);
    if (value == null) {
      return fallback;
    }
    try {
      return Long.parseLong(value);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("--" + name + " needs a number, got '" + value + "'", e);
    }
  }
}
