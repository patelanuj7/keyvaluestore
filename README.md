# keyvaluestore

[![CI](https://github.com/patelanuj7/keyvaluestore/actions/workflows/ci.yml/badge.svg)](https://github.com/patelanuj7/keyvaluestore/actions/workflows/ci.yml)

A durable key-value store in plain Java 21, with no frameworks: a write-ahead log with CRC32C
records, crash recovery, snapshots and log compaction, group commit, and a TCP server. Most of the
work went into **proving** that an acknowledged write is never lost: a harness that `kill -9`s the
server mid-write hundreds of times, and a simulated file system that cuts the power at every kind
of file operation.

**Survives 1,000 `kill -9` crash cycles and 4,800 simulated power losses with 0 lost acknowledged
writes · 42,271 ops/s with group commit (14× fsync-per-write) · p99 4.1 ms at 64 clients ·
recovery in ~50 ms from a snapshot.** Laptop numbers; see [Results](#results).

## Guarantees

1. **Durability:** once `SET`/`DEL` returns `OK`, the write survives a crash at any moment,
   including during a snapshot or compaction.
2. **Read-your-acknowledged-writes:** after restart, a key holds its last acknowledged value (or a
   newer one that was in flight at the crash), never an older one.
3. **No phantom reads:** a value is visible to readers only once it is durable, so nobody can read
   a value that a crash then takes away.
4. **Torn-write tolerance:** a partial record at the WAL tail is detected (length + CRC32C) and
   truncated; corruption anywhere else stops startup with an error instead of being skipped.
5. **Atomic snapshots:** a crash during a snapshot leaves the old or the new one, never a partial
   one.

These hold with `--fsync=always` (the default) and `--fsync=batch`. The
[design doc](docs/DESIGN.md#guarantees) lists the tests that enforce each one.

## Architecture

```mermaid
flowchart LR
    C1[client] & C2[client] -->|SET k v| A[accept loop]
    A -->|bounded queue,<br/>else ERR server busy| P[worker pool<br/>one thread per connection]
    P -->|GET: lock-free| M[(ConcurrentHashMap)]
    P -->|SET / DEL| GC[commit path<br/>committer thread<br/>with --fsync=batch]
    GC -->|"1. append batch<br/>2. one fsync"| W[[WAL segments<br/>wal-N.log]]
    GC -->|"3. apply to map<br/>4. ack every writer"| M
    S[snapshot thread] -->|roll WAL under lock,<br/>copy map off-lock| M
    S -->|"tmp, fsync, rename,<br/>dir fsync"| SN[[snapshot-N.snap]]
    S -->|delete covered segments| W
```

Recovery on startup:

```mermaid
flowchart LR
    T[delete leftover .tmp files] --> L{newest snapshot<br/>passes CRC?}
    L -->|yes| LD[load it]
    L -->|no| X[rename to .corrupt,<br/>try the previous one] --> L
    LD --> R[replay WAL records after<br/>the snapshot's seq]
    R --> TT{bad record?}
    TT -->|at the tail of the newest segment| TR[torn write: truncate, fsync]
    TT -->|anywhere else| ERR[CorruptLogException:<br/>refuse to start]
    TT -->|no| OK[serve]
    TR --> OK
```

## Quickstart

Requires JDK 21. On Windows, use `gradlew.bat` and the `.bat` launchers.

```sh
./gradlew build installDist          # compile, run all tests, build the launchers

build/install/keyvaluestore/bin/keyvaluestore --port=7379 --data-dir=data --fsync=batch
# READY port=7379
```

In another terminal, use the bundled client or `nc`:

```sh
build/install/keyvaluestore/bin/kvcli --port=7379
127.0.0.1:7379> SET greeting hello world
OK
127.0.0.1:7379> GET greeting
VALUE hello world

printf 'PING\nSTATS\n' | nc localhost 7379
```

Run the crash harness (it builds and launches the server itself), and check that it catches a
deliberately broken server:

```sh
./gradlew :harness:run --args="--iterations 50"
./gradlew :harness:run --args="--iterations 50 --server-arg --fsync=batch"
./gradlew :harness:run --args="--iterations 10 --server-arg --unsafe-buffered-wal --expect-violation"
```

Run the simulated power-loss test on its own, with its statistics, and the benchmarks:

```sh
./gradlew :test --tests '*PowerLossTest' -i | grep PowerLossTest
bench/run-benchmarks.sh throughput batch always
./gradlew :bench:run --args="--spawn-server --clients 8 --read-ratio 0.5 --duration-s 10 --preload"
```

The protocol is described in [docs/PROTOCOL.md](docs/PROTOCOL.md). Server options:

| Flag | Default | |
|---|---|---|
| `--port` | 7379 | 0 picks a free port |
| `--data-dir` | `data` | |
| `--threads` | 64 | max concurrent connections |
| `--queue` | 0 | connections that may wait for a worker before `ERR server busy` |
| `--fsync` | `always` | `batch`: group commit, same guarantees, much faster under concurrency; `never`: benchmarks only, loses data on power failure |
| `--snapshot-threshold-bytes` | 64 MiB | WAL growth that triggers a background snapshot |
| `--wal-segment-bytes` | 64 MiB | WAL segment size |

## Results

AMD Ryzen 7 5800U laptop, NVMe SSD, Windows 10, JDK 21. Read them as relative numbers; methods,
commands and caveats are in [BENCHMARKS.md](docs/BENCHMARKS.md) and
[CRASH_TESTING.md](docs/CRASH_TESTING.md).

| Test | Result |
|---|---|
| `kill -9` crash harness, `fsync=batch` | 500 cycles, 2,191,820 acknowledged writes verified, **0 lost** |
| `kill -9` crash harness, `fsync=always` | 500 cycles, 720,875 acknowledged writes verified, **0 lost** |
| Harness vs a deliberately broken server | lost writes detected in the 1st or 2nd cycle |
| Simulated power loss (`always`, `batch`) | 2 × 2,400 power losses, 136,157 writes each, **0 lost** |
| Simulated power loss, controls | no directory fsync: 400/400 seeds lose writes; `fsync=never`: 398/400 |

| Throughput (50% writes, closed loop) | 1 client | 8 clients | 64 clients | p99 at 64 |
|---|---:|---:|---:|---:|
| `fsync=always` (one fsync per write) | 2,391 | 3,064 | 3,001 | 55.0 ms |
| **`fsync=batch` (group commit)** | 2,434 | **11,303** | **42,271** | **4.1 ms** |
| `fsync=never` (not durable)¹ | 11,703 | 43,440 | 47,755 | 4.8 ms |

¹ From the v1.0 run; the other two rows were measured together on v1.1.

| Other | Result |
|---|---|
| Snapshot of 1M keys at 20k ops/s: worst pause | 130 ms → **33 ms** after copying the map off the writer lock |
| Recovery: 10M-record WAL / snapshot + 1,000 records | 3.6 s / **48 ms** |

## Design highlights

- **WAL record format:** `length | crc32c | seq | type | key | value`, big-endian, in 64 MiB
  segments created by atomic rename. The CRC covers everything after itself, so a torn or flipped
  record is always detected. A test truncates the log at *every* byte offset and flips *every*
  bit, and checks recovery each time. [More](docs/DESIGN.md#record-format)
- **Torn writes vs corruption:** a bad record at the very end of the newest segment is an
  interrupted append, so it is truncated. A bad record anywhere else, or one followed by valid
  records, means acknowledged data is damaged, and startup stops instead of silently skipping it.
  [More](docs/DESIGN.md#recovery)
- **Directory fsync:** creating, renaming or deleting a file is durable only after the *directory*
  is fsynced, so every such step is followed by one (on Linux; Java cannot do this on Windows,
  where NTFS journals metadata). The power-loss simulation shows that without them acknowledged
  writes vanish, which no `kill -9` test can see. [More](docs/DESIGN.md#directory-fsync)
- **Group commit:** one commit path appends a batch, fsyncs once, *then* updates the map and acks.
  A committer thread batches whatever queued up during the previous fsync: no timers, and batch
  size follows load (32.6 writes per fsync at 64 clients). [More](docs/DESIGN.md#group-commit---fsyncbatch)
- **Fuzzy snapshots:** only the WAL roll happens under the writer lock; the map is copied while
  writes continue. This is safe because replay is idempotent: each record sets or deletes a whole
  value. [More](docs/DESIGN.md#snapshot-pause)
- **Simulated file system:** the engine does all I/O through a small `FileIO` interface. In tests it
  runs on an in-memory file system that tracks which bytes and directory entries were fsynced and
  cuts the power at random operations, including in the middle of recovery.
  [More](docs/CRASH_TESTING.md#power-loss-simulation)
- **Tests that can fail:** each durability checker has a control that must fail (a buffered WAL for
  the harness; no directory fsync and `fsync=never` for the simulation), and CI runs them.

## Limitations and what I'd do next

- **Single node.** No replication. Next: a follower that streams the WAL from the leader (shipping
  a snapshot first if it has been compacted), with a mode that acks only after a follower has the
  write. Automatic failover would need a consensus protocol such as Raft, which this does not claim.
- **The dataset must fit in RAM**, and recovery rebuilds it in memory. Next: an LSM-tree engine
  (memtable, SSTables with bloom filters, compaction) behind the same `KvStore` interface.
- **Values are single-line UTF-8 text** on the wire, because the line is the frame. A
  length-prefixed binary command would lift that.
- **Tested on one laptop.** The `kill -9` runs here were on Windows, where directory fsync is a
  no-op; CI runs the harness on Linux on every push. The simulation proves the right fsyncs are
  issued, not that a given disk honours them.
- **The snapshot copy still allocates** a full copy of the map (about one 20–33 ms hiccup per
  snapshot at 1M keys, not yet attributed). A versioned or copy-on-write map would remove it.

## License

MIT, see [LICENSE](LICENSE).
