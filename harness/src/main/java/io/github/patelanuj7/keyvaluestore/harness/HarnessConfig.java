package io.github.patelanuj7.keyvaluestore.harness;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Command-line settings for the crash harness. */
record HarnessConfig(
    int iterations,
    int clients,
    int keys,
    long minKillMs,
    long maxKillMs,
    int resetEvery,
    long snapshotThresholdBytes,
    long walSegmentBytes,
    Path workDir,
    long seed,
    List<String> serverArgs,
    boolean expectViolation) {

  static final String USAGE =
      """
      usage: crash-harness [options]
        --iterations N              crash/recover cycles (default 500)
        --clients N                 concurrent client connections (default 8)
        --keys N                    size of the shared key space (default 200)
        --min-kill-ms N             earliest kill after the load starts (default 50)
        --max-kill-ms N             latest kill after the load starts (default 2000)
        --reset-every N             start from an empty data dir every N iterations (default 50)
        --snapshot-threshold-bytes  server snapshot trigger, small so snapshots and compaction
                                    run constantly (default 32768)
        --wal-segment-bytes N       server WAL segment size (default 16384)
        --work-dir PATH             data and logs (default build/crash-harness)
        --seed N                    random seed (default: current time)
        --server-arg ARG            extra server flag, repeatable (e.g. --server-arg
                                    --unsafe-buffered-wal)
        --expect-violation          succeed only if a violation IS found (to check that the
                                    harness catches a deliberately broken server)
      """;

  static HarnessConfig parse(String[] args) {
    Map<String, String> values = new HashMap<>();
    List<String> serverArgs = new ArrayList<>();
    boolean expectViolation = false;
    List<String> list = new ArrayList<>(Arrays.asList(args));
    for (int i = 0; i < list.size(); i++) {
      String arg = list.get(i);
      if (!arg.startsWith("--")) {
        throw new IllegalArgumentException("unexpected argument '" + arg + "'");
      }
      String name;
      String value;
      int eq = arg.indexOf('=');
      if (arg.equals("--expect-violation")) {
        expectViolation = true;
        continue;
      } else if (eq >= 0) {
        name = arg.substring(2, eq);
        value = arg.substring(eq + 1);
      } else {
        if (i + 1 >= list.size()) {
          throw new IllegalArgumentException(arg + " needs a value");
        }
        name = arg.substring(2);
        value = list.get(++i);
      }
      if (name.equals("server-arg")) {
        serverArgs.add(value);
      } else {
        values.put(name, value);
      }
    }
    HarnessConfig config =
        new HarnessConfig(
            intValue(values, "iterations", 500),
            intValue(values, "clients", 8),
            intValue(values, "keys", 200),
            longValue(values, "min-kill-ms", 50),
            longValue(values, "max-kill-ms", 2000),
            intValue(values, "reset-every", 50),
            longValue(values, "snapshot-threshold-bytes", 32 * 1024),
            longValue(values, "wal-segment-bytes", 16 * 1024),
            Path.of(values.getOrDefault("work-dir", "build/crash-harness")).toAbsolutePath(),
            longValue(values, "seed", System.currentTimeMillis()),
            List.copyOf(serverArgs),
            expectViolation);
    values.keySet().stream()
        .filter(
            k ->
                !List.of(
                        "iterations",
                        "clients",
                        "keys",
                        "min-kill-ms",
                        "max-kill-ms",
                        "reset-every",
                        "snapshot-threshold-bytes",
                        "wal-segment-bytes",
                        "work-dir",
                        "seed")
                    .contains(k))
        .findFirst()
        .ifPresent(
            k -> {
              throw new IllegalArgumentException("unknown option --" + k);
            });
    if (config.minKillMs() > config.maxKillMs() || config.minKillMs() < 0) {
      throw new IllegalArgumentException("need 0 <= min-kill-ms <= max-kill-ms");
    }
    return config;
  }

  private static int intValue(Map<String, String> values, String name, int fallback) {
    return (int) longValue(values, name, fallback);
  }

  private static long longValue(Map<String, String> values, String name, long fallback) {
    String v = values.get(name);
    try {
      return v == null ? fallback : Long.parseLong(v);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("--" + name + " needs a number, got '" + v + "'", e);
    }
  }
}
