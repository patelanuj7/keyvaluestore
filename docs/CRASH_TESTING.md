# Crash testing

The crash harness (`harness/`) checks the store's main claim: **a write that was acknowledged with
`OK` is never lost, however the process dies.** It kills the real server with `kill -9` hundreds of
times under concurrent load and checks every key after each restart.

## Results

Measured on the machine below. All numbers come from the runs listed here, with the commands shown.

| Run | Iterations | Acknowledged writes verified | Reads checked | Violations | Recovery mean / p99 / max |
|---|---|---|---|---|---|
| v1.1, group commit (`--fsync=batch`) | 500 | 2,191,820 | 984,154 | **0** | 71.6 / 156 / 299 ms |
| v1.1, default server (`--fsync=always`) | 500 | 720,875 | 327,440 | **0** | 67.6 / 146 / 173 ms |
| v1.0, default server (`--fsync=always`) | 500 | 697,462 | 314,539 | **0** | 70.1 / 150 / 165 ms |
| Deliberately broken (`--unsafe-buffered-wal`), seed 2 | stopped at 1 | n/a | n/a | **127** (all detected) | n/a |
| Deliberately broken (`--unsafe-buffered-wal`), seed 3 | stopped at 2 | n/a | n/a | **135** (all detected) | n/a |
| `--fsync=never` | 50 | 499,005 | 223,963 | 0 (see "What `kill -9` cannot see") | 78.8 / 141 / 141 ms |

The v1.1 runs were made on the final code (group commit, `FileIO`, snapshots copied off the
writer lock), because those changes touch the write and snapshot paths the harness exercises.
Group commit acknowledged three times as many writes in the same time, all verified. In each
500-iteration run, 496–499 recoveries started from a snapshot; each run took 13–14 minutes, and the
average time from process start to `READY` (JVM start-up included) was 434–440 ms.

```
./gradlew :harness:run --args="--iterations 500 --seed 20261208 --work-dir build/crash-harness-500-batch --server-arg --fsync=batch"
./gradlew :harness:run --args="--iterations 500 --seed 20261209 --work-dir build/crash-harness-500-always"
./gradlew :harness:run --args="--iterations 500 --seed 20261207 --work-dir build/crash-harness-500"
./gradlew :harness:run --args="--iterations 20 --seed 2 --server-arg --unsafe-buffered-wal"
./gradlew :harness:run --args="--iterations 10 --seed 3 --server-arg --unsafe-buffered-wal --expect-violation"
./gradlew :harness:run --args="--iterations 50 --seed 7 --server-arg --fsync=never"
```

**Machine:** AMD Ryzen 7 5800U (8 cores / 16 threads), 15.4 GiB RAM, WD PC SN530 512 GB NVMe SSD,
Windows 10 Home 10.0.19045 (NTFS), Temurin JDK 21.0.13.1. Defaults: 8 clients, 200 keys, kill after
50 to 2000 ms, snapshot threshold 32 KiB, WAL segments 16 KiB, data directory reset every 50
iterations.

**This run was on Windows, where directory fsync is a no-op** (see [DESIGN.md](DESIGN.md#directory-fsync)).
That does not weaken this result, because `kill -9` cannot observe directory fsync either way. CI
runs 25 iterations of the harness, plus the broken-mode check, on Linux (`ubuntu-latest`) on every
push, where the directory-fsync code path runs.

## What one iteration does

1. The server runs as a **separate JVM** (the same `java` binary and class path as the harness) on a
   data directory that carries over from the previous iteration.
2. Eight client threads, each with its own connection, run a mix of 55% `SET`, 15% `DEL` and 30%
   `GET` over 200 shared keys, so clients constantly overlap on the same keys.
3. After a random 50 to 2000 ms, the harness calls `Process.destroyForcibly()`. That is `SIGKILL`
   on Linux and macOS and `TerminateProcess` on Windows: the server gets no chance to run any code.
4. The server restarts on the same directory. The harness reads every key and the recovery
   details from `STATS`.
5. The verifier checks every key against the history of the iteration (below).
6. The recovered state becomes the next iteration's baseline. Every 50 iterations the directory is
   wiped and the run starts from empty.

## Verification model

Each value is `<opId>:<crc32c(key | opId)>`, where `opId` is `i<iteration>c<client>n<counter>`. So
any value read back maps to exactly one write, and a value that belongs to another key, or is
truncated or mangled, fails its checksum.

For every write, the harness records the time it was **sent** and the time its reply **arrived**. A
write whose reply had not arrived when the server was killed is **in flight**.

A write `W` is **known durable** if it was acknowledged (`OK` or `DELETED`), or if any client's
`GET` returned its value. A read is evidence too: by Guarantee 3, a value a client could read must
already be durable.

**Rule.** After recovery, a key's value (or its absence) must have been produced by some write `W`
to that key such that **no known-durable write to the same key was sent after `W`'s reply
arrived**. Otherwise that later write must come after `W` in any valid ordering, and recovering
`W`'s value means it was lost. Consequences:

- The last acknowledged write is always acceptable, and so is any write that was in flight. An
  in-flight write never replied, so nothing can be "after" it, and it may or may not have reached
  the disk.
- Two concurrent writes to the same key (each sent before the other replied) may land in either
  order.
- Absence is acceptable only if a `DEL` that may have deleted something (acknowledged `DELETED`, or
  in flight), or an empty baseline, is not superseded. A `DEL` that replied `NOT_FOUND` wrote
  nothing and explains nothing.
- A value that no write in the current iteration produced (other than the recovered baseline), or
  one with a bad checksum, is a violation. So is a `GET` during the run that returns such a value.

This generalises "the value equals the last acknowledged write, or a later in-flight one" to clients
that overlap on keys. `VerifierTest` checks the checker itself on hand-built histories (lost writes,
overlapping writes, in-flight writes, deletes that found nothing, writes seen by reads).

On a violation, the harness stops, keeps the data directory, and writes
`violation-report.txt`: the iteration, seed, each bad key with what was recovered and the writes
that explain why it is wrong, and the stderr of the killed and restarted servers. It then exits
non-zero.

## Showing the harness can fail

A crash test that never fails proves nothing. `--unsafe-buffered-wal` is a deliberately broken
server mode: it acknowledges a write as soon as the record is in a user-space buffer, and writes
the buffer to the file only every 32 KiB. This is the classic "forgot to flush the
`BufferedOutputStream` before replying" bug.

The harness finds it at once: 127 lost writes in the first iteration with seed 2, and 135 in the
second iteration with seed 3. A typical entry from the report:

```
- key key-0000: recovered <absent>
  lost write: SET i2c5n338 ACKED (sent 219.006 ms, reply 219.200 ms) was durable and sent after
  the recovered state's writer replied; writes: [... DELETE i2c0n124 ACKED ..., SET i2c5n338 ACKED]
```

CI runs this check with `--expect-violation` on every push. That flag makes the harness succeed
only if it *does* find a violation, so a change that silently blinds the checker fails the build.

## What `kill -9` cannot see

**`--fsync=never` passes.** 50 iterations, 499,005 acknowledged writes, 0 violations. This is
expected and is the most important limit of this kind of test. `kill -9` kills the *process*, but
the operating system's page cache survives it. A `write()` that returned has reached the kernel and
will reach the disk eventually, whether or not anyone called `fsync`. So process-crash testing
cannot tell a store that fsyncs from one that doesn't, and it cannot detect a missing directory
fsync either.

**No torn tails were seen.** In 500 iterations no restart had to truncate a torn record. A single
`write()` of a small record into the page cache is effectively all-or-nothing with respect to a
process kill. Torn tails come from power loss or kernel crashes, where only some of the dirty pages
reached the disk. That recovery path is therefore covered by `TruncateAtEveryOffsetTest` and
`BitFlipTest`, not by this harness.

**What this harness does prove:**
- No acknowledged write is lost when the process dies at any point: mid-request, mid-snapshot,
  mid-rename, mid-compaction.
- The ordering is right: the map is updated only after the WAL write, and the client is answered
  only after that, so no client can see or be told about a write that a crash then takes away.
- Recovery (newest snapshot plus WAL replay, skipping covered segments) reproduces exactly the
  acknowledged state, hundreds of times, with snapshots and compaction running constantly.

**What it does not prove:** power-loss safety, which depends on `fsync`, directory `fsync` and the
disk honouring flushes. The simulated file system below tests that, along with the exhaustive
truncation tests.

## Power-loss simulation

`PowerLossTest` runs the real storage engine on `SimulatedFileSystem`, an in-memory file system
that tracks what a power loss would keep (see [DESIGN.md](DESIGN.md#simulated-file-system-for-power-loss)):

- each file's bytes are durable only up to its last `force()`;
- each directory entry (a file created, renamed or deleted) is durable only after an fsync of the
  directory, which is the strict POSIX rule;
- a crash reverts everything else, optionally keeping a random prefix of data appended since the
  last `force()`, as when only some dirty pages reached the disk (a torn write);
- the crashed "process" is dead: every later call through its file handles fails.

Each run: random `SET`/`DEL` on 20 keys and explicit snapshots (with compaction) on 1 KiB WAL
segments; power is cut at a random one of the next 400 file-system mutations (a write, force,
truncate, create, rename, delete or directory fsync), and in one restart in five, again within the
first few mutations of recovery. After each restart every key must hold its last acknowledged value
or the value of the one write in flight; a write that failed in the crash must not have been
visible before it. 400 seeds × 6 power losses per configuration, in 1–10 s per configuration, as part of
`./gradlew build` on every platform (the simulation does not depend on the OS).

| Configuration | Acknowledged writes | Power losses (during recovery / during a snapshot) | Recoveries from a snapshot | Torn tails truncated | Seeds with violations |
|---|---:|---:|---:|---:|---:|
| `fsync=always` | 136,157 | 2,400 (103 / 618) | 1,840 | 663 | **0** |
| `fsync=batch` | 136,157 | 2,400 (103 / 618) | 1,840 | 663 | **0** |
| Control: directory fsyncs removed | 26,127 | 525 | 0 | 0 | **400 of 400** |
| Control: `fsync=never` | 67,912 | 834 | 347 | 0 | **398 of 400** |

(`always` and `batch` see identical sequences because the test is single-threaded and seeded, so a
batch always holds one write; concurrent group commit is covered by `GroupCommitStoreTest`,
`FuzzySnapshotTest` and the crash harness.) The counts are printed by the test; run
`./gradlew :test --tests '*PowerLossTest' -i` to see them.

**Both controls are bugs that `kill -9` cannot see.** With directory fsyncs removed, a newly created
WAL segment or a renamed snapshot simply vanishes at the next power loss, taking acknowledged writes
with it; with `fsync=never`, the tail of the log does. The crash harness passes `fsync=never` (see
above), and would pass a store without directory fsyncs, because the kernel's page cache and
directory cache survive a process kill. The build fails if either control ever stops detecting
violations.

**What this does and does not prove.** It shows that the engine issues the right fsyncs, in the
right order, for every crash point the random schedule reaches, under the POSIX durability
contract. It does not show that a real disk honours `fsync` (some consumer drives acknowledge
flushes they have only cached), and its model is simpler than a real file system: directories are
durable as soon as they are created, and unsynced data within a file is lost or kept as a prefix
but never reordered.
