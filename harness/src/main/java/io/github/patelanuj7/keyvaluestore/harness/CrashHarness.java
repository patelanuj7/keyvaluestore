package io.github.patelanuj7.keyvaluestore.harness;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.github.patelanuj7.keyvaluestore.client.KvClient;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SplittableRandom;
import java.util.stream.Stream;

/**
 * Crash-test harness: repeatedly runs the server as a separate process under concurrent load, kills
 * it with {@code kill -9} at a random moment, restarts it on the same data directory, and checks
 * that no acknowledged write was lost. See {@code docs/CRASH_TESTING.md}.
 *
 * <p>Exit status: 0 if every iteration verified (or, with {@code --expect-violation}, if a
 * violation was found), 1 otherwise, 2 for bad arguments.
 */
public final class CrashHarness {

  private final HarnessConfig config;
  private final Path dataDir;
  private final Path logsDir;
  private final List<String> keys = new ArrayList<>();
  private final List<String> serverArgs = new ArrayList<>();
  private int serverStarts;

  private CrashHarness(HarnessConfig config) {
    this.config = config;
    this.dataDir = config.workDir().resolve("data");
    this.logsDir = config.workDir().resolve("logs");
    for (int k = 0; k < config.keys(); k++) {
      keys.add("key-%04d".formatted(k));
    }
    serverArgs.add("--threads=" + (config.clients() + 8));
    serverArgs.add("--snapshot-threshold-bytes=" + config.snapshotThresholdBytes());
    serverArgs.add("--wal-segment-bytes=" + config.walSegmentBytes());
    serverArgs.addAll(config.serverArgs());
  }

  public static void main(String[] args) throws Exception {
    HarnessConfig config;
    try {
      config = HarnessConfig.parse(args);
    } catch (IllegalArgumentException e) {
      System.err.println("error: " + e.getMessage());
      System.err.print(HarnessConfig.USAGE);
      System.exit(2);
      return;
    }
    System.exit(new CrashHarness(config).run());
  }

  private int run() throws Exception {
    deleteRecursively(config.workDir());
    Files.createDirectories(logsDir);
    System.out.printf(
        "crash harness: %d iterations, %d clients, %d keys, kill after %d-%d ms, seed %d%n"
            + "server args: %s%nwork dir: %s%n",
        config.iterations(),
        config.clients(),
        config.keys(),
        config.minKillMs(),
        config.maxKillMs(),
        config.seed(),
        serverArgs,
        config.workDir());

    SplittableRandom random = new SplittableRandom(config.seed());
    History history = new History();
    history.resetBaseline(allAbsent());
    ServerProcess server = startServer();
    List<Long> recoveryMs = new ArrayList<>();
    List<Long> readyMs = new ArrayList<>();
    long ackedWrites = 0;
    long reads = 0;
    long tornTails = 0;
    long recoveriesFromSnapshot = 0;
    Instant started = Instant.now();

    for (int iteration = 1; iteration <= config.iterations(); iteration++) {
      Workload workload =
          new Workload(history, iteration, config.clients(), keys, random.nextLong());
      workload.start(server.port());
      long delay =
          config.minKillMs() + random.nextLong(config.maxKillMs() - config.minKillMs() + 1);
      Thread.sleep(delay);
      ServerProcess killed = server;
      killed.kill();
      workload.awaitStopped();

      long restartStarted = System.nanoTime();
      try {
        server = startServer();
      } catch (IOException e) {
        return report(
            iteration,
            List.of(
                new Verifier.Violation(
                    "-", "-", "server failed to restart after the crash: " + e.getMessage())),
            killed,
            null,
            "");
      }
      readyMs.add(Duration.ofNanos(System.nanoTime() - restartStarted).toMillis());

      Map<String, Optional<String>> recovered = new LinkedHashMap<>();
      String stats;
      try (KvClient client = KvClient.connect("127.0.0.1", server.port(), Duration.ofSeconds(30))) {
        stats = client.stats();
        for (String key : keys) {
          recovered.put(key, client.get(key));
        }
      }
      recoveryMs.add(statsField(stats, "recovery_ms"));
      tornTails += statsField(stats, "recovery_truncated_bytes") > 0 ? 1 : 0;
      recoveriesFromSnapshot += statsField(stats, "recovery_snapshot_seq") > 0 ? 1 : 0;

      List<Verifier.Violation> violations = new ArrayList<>(Verifier.check(history, recovered));
      for (String anomaly : workload.readAnomalies()) {
        violations.add(new Verifier.Violation("-", "-", anomaly));
      }
      ackedWrites += history.acknowledgedWrites();
      reads += workload.reads();
      if (!violations.isEmpty()) {
        server.kill();
        return report(iteration, violations, killed, server, stats);
      }

      history.resetBaseline(recovered);
      if (iteration % config.resetEvery() == 0 && iteration < config.iterations()) {
        server.kill();
        deleteRecursively(dataDir);
        history.resetBaseline(allAbsent());
        server = startServer();
      }
      if (iteration % 10 == 0 || iteration == config.iterations()) {
        System.out.printf(
            "iteration %d/%d: %,d acknowledged writes verified so far, last recovery %d ms%n",
            iteration, config.iterations(), ackedWrites, recoveryMs.getLast());
      }
    }
    server.kill();

    String summary =
        ("%d iterations, %,d acknowledged writes verified, %,d reads checked, 0 violations,"
                + " recovery mean %.1f ms, p99 %d ms, max %d ms (restart to READY: mean %.0f ms),"
                + " %d recoveries from a snapshot, %d torn tails truncated, %s elapsed, seed %d")
            .formatted(
                config.iterations(),
                ackedWrites,
                reads,
                mean(recoveryMs),
                percentile(recoveryMs, 0.99),
                percentile(recoveryMs, 1.0),
                mean(readyMs),
                recoveriesFromSnapshot,
                tornTails,
                Duration.between(started, Instant.now()).withNanos(0),
                config.seed());
    System.out.println(summary);
    Files.writeString(config.workDir().resolve("summary.txt"), summary + System.lineSeparator());
    if (config.expectViolation()) {
      System.out.println("FAILED: --expect-violation was given but no violation was found");
      return 1;
    }
    return 0;
  }

  private ServerProcess startServer() throws IOException, InterruptedException {
    Files.createDirectories(dataDir);
    serverStarts++;
    Path prefix = logsDir.resolve("server-%05d".formatted(serverStarts));
    // Keep only the logs of the last few server runs.
    Path stale = logsDir.resolve("server-%05d".formatted(serverStarts - 4));
    Files.deleteIfExists(Path.of(stale + ".out"));
    Files.deleteIfExists(Path.of(stale + ".err"));
    return ServerProcess.start(dataDir, serverArgs, prefix, 60_000);
  }

  private int report(
      int iteration,
      List<Verifier.Violation> violations,
      ServerProcess killed,
      ServerProcess restarted,
      String stats)
      throws IOException {
    StringBuilder text = new StringBuilder();
    text.append("VIOLATION in iteration ").append(iteration).append('\n');
    text.append("seed ").append(config.seed()).append(", server args ").append(serverArgs);
    text.append('\n').append("data directory kept at ").append(dataDir).append("\n\n");
    text.append(violations.size()).append(" violation(s):\n");
    for (Verifier.Violation v : violations.subList(0, Math.min(20, violations.size()))) {
      text.append("- key ")
          .append(v.key())
          .append(": recovered ")
          .append(v.recovered())
          .append("\n  ")
          .append(v.explanation())
          .append('\n');
    }
    text.append("\nrecovered server STATS: ").append(stats).append('\n');
    text.append("\n--- killed server stderr (").append(killed.stderrLog()).append(") ---\n");
    text.append(ServerProcess.tail(killed.stderrLog())).append('\n');
    if (restarted != null) {
      text.append("\n--- restarted server stderr (")
          .append(restarted.stderrLog())
          .append(") ---\n");
      text.append(ServerProcess.tail(restarted.stderrLog())).append('\n');
    }
    Path reportFile = config.workDir().resolve("violation-report.txt");
    Files.writeString(reportFile, text, UTF_8);
    System.out.printf(
        "VIOLATION in iteration %d: %d violation(s), first ones:%n", iteration, violations.size());
    for (Verifier.Violation v : violations.subList(0, Math.min(3, violations.size()))) {
      System.out.printf(
          "- key %s: recovered %s%n  %s%n",
          v.key(),
          v.recovered(),
          v.explanation().length() > 400
              ? v.explanation().substring(0, 400) + "..."
              : v.explanation());
    }
    System.out.println("report written to " + reportFile);
    if (config.expectViolation()) {
      System.out.println("OK: the harness detected the violation it was expected to find");
      return 0;
    }
    return 1;
  }

  private Map<String, Optional<String>> allAbsent() {
    Map<String, Optional<String>> absent = new LinkedHashMap<>();
    keys.forEach(k -> absent.put(k, Optional.empty()));
    return absent;
  }

  static long statsField(String stats, String name) {
    for (String field : stats.split(" ")) {
      if (field.startsWith(name + "=")) {
        return Long.parseLong(field.substring(name.length() + 1));
      }
    }
    throw new IllegalStateException("STATS has no field " + name + ": " + stats);
  }

  static double mean(List<Long> values) {
    return values.stream().mapToLong(Long::longValue).average().orElse(0);
  }

  static long percentile(List<Long> values, double p) {
    if (values.isEmpty()) {
      return 0;
    }
    List<Long> sorted = values.stream().sorted().toList();
    int index = (int) Math.ceil(p * sorted.size()) - 1;
    return sorted.get(Math.max(0, Math.min(sorted.size() - 1, index)));
  }

  private static void deleteRecursively(Path dir) throws IOException {
    if (!Files.exists(dir)) {
      return;
    }
    List<Path> paths;
    try (Stream<Path> walk = Files.walk(dir)) {
      paths = walk.sorted(Comparator.reverseOrder()).toList();
    }
    for (Path p : paths) {
      Files.deleteIfExists(p);
    }
  }
}
