package io.github.patelanuj7.keyvaluestore.bench;

import io.github.patelanuj7.keyvaluestore.recovery.RecoveryReport;
import io.github.patelanuj7.keyvaluestore.store.DurableKvStore;
import io.github.patelanuj7.keyvaluestore.store.FsyncMode;
import io.github.patelanuj7.keyvaluestore.store.StoreOptions;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Measures how long {@link DurableKvStore#open} takes to recover, as a function of WAL size, with
 * and without a recent snapshot.
 *
 * <p>For each record count, the WAL is written once with automatic snapshots off (writing uses
 * {@code fsync=never} only to build the files quickly; recovery reads them the same way either
 * way). The store is then reopened several times and the median recovery time reported. Then a
 * snapshot is taken, a few more records are written, and the reopen is timed again.
 *
 * <pre>
 * recovery-benchmark [--records 100000,1000000,10000000] [--keys 100000] [--value-size 100]
 *                    [--repeats 5] [--dir build/recovery-bench] [--csv PATH]
 * </pre>
 */
public final class RecoveryBenchmark {

  private RecoveryBenchmark() {}

  public static void main(String[] args) throws Exception {
    String records = "100000,1000000,10000000";
    int keys = 100_000;
    int valueSize = 100;
    int repeats = 5;
    Path dir = Path.of("build/recovery-bench");
    Path csv = null;
    for (int i = 0; i + 1 < args.length; i += 2) {
      switch (args[i]) {
        case "--records" -> records = args[i + 1];
        case "--keys" -> keys = Integer.parseInt(args[i + 1]);
        case "--value-size" -> valueSize = Integer.parseInt(args[i + 1]);
        case "--repeats" -> repeats = Integer.parseInt(args[i + 1]);
        case "--dir" -> dir = Path.of(args[i + 1]);
        case "--csv" -> csv = Path.of(args[i + 1]);
        default -> throw new IllegalArgumentException("unknown option " + args[i]);
      }
    }
    List<String> rows = new ArrayList<>();
    rows.add("records,keys,value_size,wal_bytes,mode,median_ms,min_ms,max_ms,replayed_records");
    byte[] value = "v".repeat(valueSize).getBytes(java.nio.charset.StandardCharsets.UTF_8);
    for (String r : records.split(",")) {
      long count = Long.parseLong(r.trim());
      Path data = dir.toAbsolutePath().resolve("records-" + count);
      deleteRecursively(data);
      StoreOptions build =
          StoreOptions.builder().snapshotThresholdBytes(0).fsyncMode(FsyncMode.NEVER).build();
      long walBytes;
      try (DurableKvStore store = DurableKvStore.open(data, build)) {
        for (long i = 0; i < count; i++) {
          store.set("key" + (i % keys), value);
        }
        walBytes = store.walBytes();
      }
      rows.add(time(count, keys, valueSize, walBytes, "wal-only", data, repeats));

      try (DurableKvStore store = DurableKvStore.open(data, build)) {
        store.snapshot().join();
        for (int i = 0; i < 1_000; i++) {
          store.set("key" + (i % keys), value);
        }
        walBytes = store.walBytes();
      }
      rows.add(time(count, keys, valueSize, walBytes, "snapshot+1000", data, repeats));
      deleteRecursively(data);
    }
    rows.forEach(System.out::println);
    if (csv != null) {
      if (csv.getParent() != null) {
        Files.createDirectories(csv.getParent());
      }
      Files.write(csv, rows);
    }
  }

  private static String time(
      long records, int keys, int valueSize, long walBytes, String mode, Path data, int repeats) {
    List<Long> millis = new ArrayList<>();
    long replayed = 0;
    for (int i = 0; i < repeats; i++) {
      try (DurableKvStore store = DurableKvStore.open(data, StoreOptions.defaults())) {
        RecoveryReport report = store.recoveryReport();
        millis.add(report.duration().toMillis());
        replayed = report.recordsReplayed();
      }
    }
    millis.sort(Comparator.naturalOrder());
    String row =
        String.format(
            Locale.ROOT,
            "%d,%d,%d,%d,%s,%d,%d,%d,%d",
            records,
            keys,
            valueSize,
            walBytes,
            mode,
            millis.get(millis.size() / 2),
            millis.getFirst(),
            millis.getLast(),
            replayed);
    System.err.println(row);
    return row;
  }

  private static void deleteRecursively(Path dir) throws java.io.IOException {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
