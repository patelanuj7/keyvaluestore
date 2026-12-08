# Benchmarks

Every number here comes from a run on the machine below, with the command that produced it. Raw
summaries are in [`bench/results/`](../bench/results).

**Machine:** AMD Ryzen 7 5800U (8 cores / 16 threads), 15.4 GiB RAM, WD PC SN530 512 GB NVMe SSD,
Windows 10 Home 10.0.19045 (NTFS), Temurin JDK 21.0.13.1. The load generator and the server run on
the same machine and talk over loopback, so they compete for CPU. The server is a separate JVM
(`-Xmx4g`) started by the load generator.

**Read these as relative numbers.** A laptop NVMe drive with a volatile write cache, on Windows,
is not a production server. In particular, the cost of an fsync (`FlushFileBuffers` here) decides
almost everything in the write path, and it varies by an order of magnitude between devices.

## How to reproduce

```sh
bench/run-benchmarks.sh throughput always never   # experiment 1
bench/run-benchmarks.sh mix                       # experiment 2
bench/run-benchmarks.sh snapshot-pause            # experiment 3
bench/run-benchmarks.sh recovery                  # experiment 4
```

The script builds `:bench:installDist` and runs the load generator
(`io.github.patelanuj7.keyvaluestore.bench.LoadGenerator`) or the recovery benchmark. Each
load-generator run starts a fresh server on an empty data directory, `SET`s every key once
(`--preload`), runs a 5 s unmeasured warm-up, then measures for 30 s (60 s for the snapshot
experiment). Keys are `key0` .. `key99999`; values are 100 bytes.

### Measuring latency honestly

Latencies are recorded per request in an HdrHistogram (3 significant digits).

- **Closed loop** (experiments 1 and 2): each client sends a request, waits for the reply, sends
  the next. This finds the maximum throughput, but its latencies are *service times*: when the
  server stalls, the clients stop sending, so the requests that would have queued during the stall
  are never measured. This is **coordinated omission**.
- **Fixed rate** (experiment 3, `--rate`): each client follows a schedule of *intended* start times
  and measures latency from the intended time, not from when it actually got to send. A 100 ms
  stall then shows up as a queue of requests with latencies from 100 ms down to 0, which is what
  users of a real service would see. Use this mode to measure pauses.

**A bug in my own generator, found while doing this.** The first fixed-rate run reported a p50 of
5 ms for a server that answers in 0.1 ms. On Windows, `LockSupport.parkNanos(400 µs)` sleeps for a
whole ~15.6 ms timer tick (measured: p50 15.97 ms), so each client sent its requests in 16 ms bursts,
and measuring from the intended time charged each request for the generator's own oversleep. The
clients now spin for waits under 20 ms, which costs a core per client thread, so the fixed-rate
experiment uses 4 clients. The earlier run was discarded.

## 1. fsync cost: `always` vs `never`

50% reads / 50% writes, uniform keys, closed loop.

| fsync | Clients | ops/s | p50 | p99 | p99.9 | max |
|---|---:|---:|---:|---:|---:|---:|
| always | 1 | 2,489 | 0.62 ms | 0.93 ms | 1.38 ms | 13.4 ms |
| always | 8 | 3,031 | 0.18 ms | 6.67 ms | 31.8 ms | 50.3 ms |
| always | 64 | 3,017 | 0.25 ms | 76.4 ms | 118.7 ms | 124.8 ms |
| never | 1 | 11,703 | 0.08 ms | 0.17 ms | 0.28 ms | 8.2 ms |
| never | 8 | 43,440 | 0.17 ms | 0.41 ms | 0.59 ms | 41.5 ms |
| never | 64 | 47,755 | 0.21 ms | 4.76 ms | 7.10 ms | 39.8 ms |

([`throughput.csv`](../bench/results/throughput.csv))

**With `fsync=always`, throughput does not scale with clients at all.** Writes are serialized by
the writer lock and each one waits for its own fsync, so the store does about 1,500 writes/s
(one fsync ≈ 0.66 ms on this drive) whether 1 or 64 clients are asking. More clients only make the
queue for the lock longer: p99 grows from 0.9 ms to 76 ms. Reads never take the lock, which is why
the p50 *drops* with more clients: at 8 and 64 clients the median request is a read that does not
wait for anyone.

**Without fsync, the same code is 4–16× faster** and scales to about 8 clients, after which the
laptop's cores (shared with the load generator) are the limit. That gap is the price of durability,
and it is what group commit (planned next) attacks.

## 2. Read-heavy vs write-heavy

8 clients, `fsync=always`, closed loop.

| Reads | Keys | ops/s | p50 | p99 | p99.9 | max |
|---|---|---:|---:|---:|---:|---:|
| 95% | uniform | 27,492 | 0.11 ms | 4.50 ms | 5.58 ms | 26.9 ms |
| 95% | Zipfian (θ = 0.99) | 27,264 | 0.11 ms | 4.35 ms | 5.80 ms | 47.9 ms |
| 50% | uniform | 3,044 | 0.18 ms | 6.59 ms | 31.4 ms | 50.6 ms |
| 50% | Zipfian (θ = 0.99) | 3,041 | 0.22 ms | 7.08 ms | 29.1 ms | 50.5 ms |

([`mix.csv`](../bench/results/mix.csv))

**The write rate is the same in every row:** 27,492 × 5% ≈ 1,375 writes/s and 3,044 × 50% ≈ 1,520
writes/s. In a closed loop each client spends almost all its time waiting for its occasional write,
so total throughput ≈ fsync rate ÷ write fraction. Reads are almost free: a `ConcurrentHashMap`
lookup.

**Zipfian keys change nothing,** because there is no per-key contention to make worse: all writes
already share one lock, and reads never block. Skew would matter for a cache or an LSM tree, not
for this design.

## 3. Latency spike during snapshots

1M keys (about 120 MB of values), `fsync=never` (to isolate the snapshot from fsync latency),
fixed rate of 20,000 ops/s from 4 clients, 50% writes, snapshot threshold 16 MiB, so a snapshot
starts every ~12 s. The per-second timeline is in
[`snapshot-pause-v1.0.0-timeline.csv`](../bench/results/snapshot-pause-v1.0.0-timeline.csv).

| | p50 | p99 | p99.9 | max |
|---|---:|---:|---:|---:|
| whole run (60 s, 6 snapshots) | 0.09 ms | 75.6 ms | 122.6 ms | 144.3 ms |

([`snapshot-pause.csv`](../bench/results/snapshot-pause.csv), row `snapshot-pause-v1.0.0`)

The median is unaffected, but **every snapshot causes a one-second window whose p99 is 100–140
ms**, against a typical per-second p99.9 of 0.4 ms. The cause is step 1 of a snapshot: under the
writer lock, the WAL is rolled and the map *copied* (`new HashMap<>(map)`), which for 1M keys
takes on the order of 100 ms judging by the spikes, and every write waits for it; at a fixed rate, the requests behind them queue
up. Writing the file and compaction run off the lock and do not show up. In closed-loop mode the
same stall would have been nearly invisible (a few slow requests), which is why this experiment
uses a fixed rate.

## 4. Recovery time vs log size

Time for `DurableKvStore.open` to recover, median of 5 opens (min–max in brackets). 100,000
distinct keys, 100-byte values; the WAL holds *N* `SET` records cycling over those keys.
"Snapshot + 1,000" is the same data after a snapshot and 1,000 more writes. Measured in-process by
`RecoveryBenchmark`; the file cache is warm, since the files were just written.

| WAL records | WAL size | WAL only | Snapshot + 1,000 records |
|---:|---:|---:|---:|
| 100,000 | 13 MB | 81 ms (58–166) | 62 ms (46–119) |
| 1,000,000 | 133 MB | 413 ms (358–475) | 47 ms (45–52) |
| 10,000,000 | 1.33 GB | 3,590 ms (3,529–3,642) | 48 ms (47–59) |

([`recovery.csv`](../bench/results/recovery.csv))

- **WAL-only recovery is linear in the log:** about 360 ns and 133 bytes per record, or ~370 MB/s,
  which includes reading, CRC32C-checking and decoding every record and applying it to the map.
- **With a snapshot, recovery is flat at ~50 ms**: it loads 100,000 entries and replays 1,000
  records, whatever the log's history. This is what snapshots are for. The 100,000 row is slower
  only because it ran first, while the JIT was still warming up (its minimum is 46 ms).
- **The log is still on disk in the snapshot case** (the WAL size barely changes): with a single
  snapshot, compaction keeps the whole log as the fallback in case that snapshot is corrupt, and
  deletes it after the second snapshot. Recovery does not read it; it skips every segment the
  snapshot covers.

For a real `kill -9`, the time from process start to `READY` also includes JVM start-up: the crash
harness measured 434 ms on average ([CRASH_TESTING.md](CRASH_TESTING.md#results)).

## What these numbers say

- The write path is **fsync-bound**. Everything else (parsing, the map, the WAL encoding) is cheap
  next to one `force()`, so the only big lever is to fsync less often per write: group commit.
- The snapshot's O(n) copy under the writer lock is a **visible tail-latency problem** at 1M keys.
- Recovery is fast as long as snapshots keep the replayed log short, which the size trigger does.
