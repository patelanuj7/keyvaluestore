# Design

This document records the design decisions behind keyvaluestore, phase by phase, and why
they were made.

## Guarantees

These are the contract the whole project is built around. Each one is enforced by tests, listed
next to it.

1. **Durability.** If a client received `OK` for `SET`/`DEL`, that write survives a process crash
   (`kill -9`) at any moment, including during snapshotting and compaction, with `fsync=always` or
   `fsync=batch`. *Tests:* `DurableKvStoreTest`, `TruncateAtEveryOffsetTest`, `CrashPointTest`,
   `PowerLossTest` (simulated power loss), `GroupCommitStoreTest`, and the `kill -9` crash harness.
2. **Read-your-acknowledged-writes.** After restart, `GET` returns the value of the last
   acknowledged write to that key, or a later one that was in flight at crash time, never an older
   one. *Tests:* `TruncateAtEveryOffsetTest`, `DurableKvStorePropertyTest`, `PowerLossTest`,
   `FuzzySnapshotTest`, and the crash harness.
3. **No phantom reads of non-durable data.** A value becomes visible to readers only once it is
   durable, so a client can never read a value that then disappears after a crash. Enforced by
   construction (the map is updated only after `force()`; see "Write path" and "Group commit"),
   and checked by `PowerLossTest` (a write that failed in a crash must not have been visible) and
   by the crash harness (every value a client read must survive).
4. **Torn-write tolerance.** A partially written record at the WAL tail is detected (length + CRC)
   and truncated on recovery. Corruption anywhere other than the tail stops startup with a clear
   error and is never silently skipped. *Tests:* `TruncateAtEveryOffsetTest`, `BitFlipTest`,
   `RecoveryManagerTest`, and `PowerLossTest`, whose simulated crashes keep random prefixes of
   unsynced appends (663 torn tails truncated in one run).
5. **Atomic snapshots.** A crash during snapshotting leaves either the old snapshot or the new one,
   never a partial one. *Tests:* `CrashPointTest`, `SnapshotFileTest`,
   `RecoveryWithSnapshotTest`.

**Limits.** `kill -9` tests *process* crashes: the OS page cache survives them, so on its own it
does not prove power-loss safety. The simulated file system (Phase 7) covers power loss under the
POSIX contract; it cannot prove that a particular disk honours flushes. Single node only. Values
are held in memory, so the dataset must fit in RAM.

## Phase 0: Project skeleton

- **Plain JDK, no frameworks.** Sockets, threads, `FileChannel` and `CRC32C` are all in the JDK.
  The point is to show the mechanics, not hide them behind Netty or Spring.
- **Gradle multi-module.** The root project is the store and server. `harness` (crash testing) and
  `bench` (load generation) are separate modules that depend on it, so test tooling never leaks
  into the server jar.
- **Formatting is enforced, not suggested.** Spotless with google-java-format runs as part of
  `gradlew build`, and the compiler runs with `-Xlint:all -Werror`.
- **CI on Linux.** The developer machine is Windows, but CI runs on `ubuntu-latest`. That matters
  for durability: directory fsync is only possible on POSIX systems (see Phase 2), so the code path
  that matters most is exercised in CI.

## Phase 1: In-memory store

- **`KvStore` interface.** `get`, `set`, `delete`, `size`, `close`. Values are `byte[]` because the
  store is agnostic to encoding; keys are `String` because they travel through a text protocol.
- **Validation lives in one place** (`KeyValueLimits`). Keys are 1 to 256 bytes *of UTF-8* (the
  check is on the encoded length, so 128 two-byte characters fit but 129 do not), with no
  whitespace, control characters or unpaired surrogates. Those rules make a key safe to embed in the
  line protocol, where a space separates key from value. Values are capped at 64 KiB by default,
  configurable per store.
- **Defensive copies** on `set` and `get`. A `byte[]` is mutable, so without copies a caller could
  change a stored value after it was written, which would make every durability argument void.
- **`ConcurrentHashMap`** gives per-key linearizable reads and writes without a global lock. Phase 2
  keeps this map and adds a single writer lock in front of it; readers stay lock-free.
- **Testing.** Unit tests for semantics, a 16-thread concurrency test (disjoint keys must all be
  visible, overlapping keys must never show a torn or foreign value), and a jqwik model-based test
  that runs random op sequences against both the store and a `HashMap`. The generator and model are
  in `KvStoreModel` so every later `KvStore` implementation is held to the same model.

## Phase 2: Write-ahead log and crash recovery

### Record format

All integers are big-endian.

```
 0        4        8                16   17       21        21+k      25+k        25+k+v
 +--------+--------+----------------+----+--------+---------+---------+-----------+
 | length | crc32c |      seq       |type| keyLen |   key   | valLen  |   value   |
 | int32  | int32  |     int64      |int8| int32  | k bytes | int32   |  v bytes  |
 +--------+--------+----------------+----+--------+---------+---------+-----------+
                   \_____________ covered by crc32c, length bytes long ___________/

 type: 1 = SET, 2 = DELETE (valLen = 0)
```

- **`length` first** so a reader knows where a record should end before parsing it, and can tell
  "the file ended early" (a torn write) apart from "the bytes are wrong".
- **CRC32C** (Castagnoli) because the JDK has an intrinsic for it (`java.util.zip.CRC32C` uses the
  SSE4.2 / ARMv8 CRC instructions) and it detects all burst errors up to 32 bits. The length field
  is not covered, but a damaged length makes the CRC run over the wrong bytes, so it is still
  caught. `BitFlipTest` checks every single-bit flip.
- **`seq` in every record**, increasing by exactly one across the whole log. Recovery checks this,
  so a missing segment or a misplaced record is detected as a gap.
- The decoder rejects lengths outside `[17, 17 + 256 + 16 MiB]` before computing any checksum.
  That is why the configurable value limit has a hard cap: the plausibility bound must not depend
  on per-store settings.

### Segments

The WAL is a sequence of files `wal-<startSeq, 20 digits>.log`. Each starts with a 24-byte header:
magic `SKVWAL01`, format version, `startSeq` and a CRC32C over those. The writer rolls to a new
segment when the next record would push the current one past the threshold (default 64 MiB).
Segments exist so that Phase 3 can delete old log by deleting whole files.

A new segment is created as `wal-N.log.tmp`, its header is written and fsynced, the file is
atomically renamed to `wal-N.log`, and the directory is fsynced. So a segment with a half-written
header can only appear through actual damage, and recovery deletes leftover `.tmp` files.

### Write path

```
set(key, value):
  validate, copy value                     (outside the lock)
  lock writeLock
    seq = lastSeq + 1
    channel.write(record) ; channel.force(false)     <- durable here
    map.put(key, value)                              <- visible here
    lastSeq = seq
  unlock
  return                                             <- client gets OK
```

- **One `ReentrantLock` for writers, none for readers.** Readers go straight to the
  `ConcurrentHashMap`. Since the map is changed only after `force()` returns, a reader can only ever
  see durable values (Guarantee 3) without any read-side locking.
- **`force(false)`** is `fdatasync` on Linux: it flushes the data and the metadata needed to read it
  back (the file size), but not timestamps. On Windows it is `FlushFileBuffers`.
- **Throughput is one fsync per write.** That is the price of the simplest obviously-correct
  design. Group commit (Phase 7) batches many writes into one fsync without changing the
  guarantees.
- **Fail-stop on I/O errors.** If `write` or `force` throws, the store refuses further writes until
  it is reopened. Two reasons: the file may now end in a partial record, and appending after it
  would turn a torn tail into mid-log corruption; and after a failed `fsync`, Linux may have marked
  the dirty pages clean, so a retried `fsync` can succeed without the data being on disk (the 2018
  "fsyncgate" issue found by PostgreSQL). Replaying the log on restart is the only reliable
  recovery.
- **Deleting a missing key writes nothing.** Writers are serialized, so the presence check under
  the lock cannot be invalidated before the record is logged.
- **A `LOCK` file** with an OS file lock stops two processes from appending to the same WAL. The OS
  releases it when the process dies, so `kill -9` never leaves a stale lock.

### Directory fsync

`fsync` on a file makes its contents durable. The *name* of the file is an entry in the parent
directory, which is a separate inode. After creating or renaming a file, a power loss can lose the
name even though the data was flushed, unless the directory is fsynced too. `FileSync.fsyncDirectory`
does that on Linux/macOS (`FileChannel.open(dir, READ).force(true)`). On Windows, Java cannot open
a directory handle (the call throws), so it is a no-op there; NTFS journals metadata itself. CI runs
on Linux, so the real code path is the one tested there. Note that `kill -9` cannot catch a missing
directory fsync, because the page cache survives a process crash. The simulated file system in
Phase 7 can.

### Recovery

`RecoveryManager` runs on open:

1. Delete leftover `wal-*.log.tmp` files (segment creations that never reached the rename).
2. Replay segments in `startSeq` order. Each segment must start at the previous one's last seq + 1,
   and seqs inside it must increase by one.
3. When a record fails to decode, look for **any valid record with a higher seq anywhere after it**
   in the file, trying every byte offset. (A damaged length field means record boundaries after the
   damage are unknown, so stepping by "length" is not enough. Most offsets are rejected by the
   length check before a CRC is computed.)
   - Nothing valid after it, and this is the **newest** segment: a torn append. The append never
     returned, so the write was never acknowledged. Log a warning, truncate the file to the last
     good record, fsync, continue.
   - Anything else (a valid record follows, or the segment is not the newest): those bytes were
     durable and acknowledged. Throw `CorruptLogException` and do not touch the file.
4. A newest segment shorter than its header holds no records and is deleted. A short older segment
   is corruption.
5. Return a `RecoveryReport` (segments, records replayed, bytes truncated, last seq, duration).

**A torn tail and a bit flip in the last record look the same.** If the disk corrupts the newest
record after it was acknowledged, recovery truncates it, losing that one write. No checksum-based
design can tell those cases apart without extra redundancy (for example, replicas). This is a
documented limit, not a silent one: the truncation is logged and reported.

**A value that contains an encoded WAL record** could, in principle, fool the forward scan after a
torn tail into reporting corruption (a false alarm that stops startup, never data loss). It would
need a correct CRC and a higher seq than any real record. I accept this; the fix would be a
per-segment random salt mixed into each CRC.

### Tests

- `WalRecordCodecTest`: round trips at the size limits, the exact byte layout, every strict prefix
  is "incomplete", every single-bit flip is detected.
- `TruncateAtEveryOffsetTest`: for **every byte offset** in the final segment of a multi-segment
  log, copy the directory, truncate there, recover, and assert the state is exactly the prefix of
  complete records, the reported truncation is right, and the repaired log accepts new writes that
  survive another restart.
- `BitFlipTest`: flips **every bit** of a segment one at a time. In the newest record the damage is
  truncated (never applied); anywhere earlier, header included, recovery throws and leaves the file
  untouched.
- `RecoveryManagerTest`: torn tail in an older segment, a missing middle segment (gap), short
  segments, leftover `.tmp` files.
- `DurableKvStorePropertyTest`: the Phase 1 `HashMap` model with random reopen steps and 1 KiB
  segments.

## Phase 3: Snapshots and log compaction

### Snapshot format

```
header   | magic "SKVSNAP1" (8) | version int32 | lastSeq int64 | entryCount int64 |
entries  | keyLen int32 | key | valLen int32 | value |   x entryCount
footer   | crc32c int32 over every byte before it |
```

The reader streams the file once, loading entries as it goes, and checks the footer CRC at the
end. If anything fails, the partially loaded map is discarded. `SnapshotFileTest` checks that every
single-bit flip and every truncation is rejected.

### Taking a snapshot

```
snapshot thread                                 writers
---------------                                 -------
lock writeLock                                  (blocked)
  wal.roll(lastSeq + 1)   <- new segment
  copy = new HashMap(map)   O(n) pause
  seq = lastSeq
unlock                                          (resume, append to new segment)
write snapshot-<seq>.tmp, fsync
rename -> snapshot-<seq>.snap (ATOMIC_MOVE)
fsync directory
compact
```

- **Rolling the WAL first** makes the snapshot boundary a segment boundary, so every older segment
  can later be deleted as a whole file. No log rewriting is ever needed.
- **The map copy is a consistent cut at `seq`** because writers change the map only under the
  writer lock. It is a shallow copy: stored `byte[]` values are never mutated after insertion. The
  copy is an O(n) pause for writers; it is measured in Phase 6. *(Phase 7 moved the copy off the
  lock, making it fuzzy but still safe to recover from; see [Snapshot pause](#snapshot-pause).)*
- **One snapshot at a time**, on a single background thread. `snapshot()` returns a
  `CompletableFuture`; automatic snapshots are queued when the WAL has grown by
  `snapshotThresholdBytes` (default 64 MiB) since the last one, with a flag so at most one automatic
  snapshot is queued.
- **A failed snapshot loses nothing.** The WAL is untouched until a new snapshot is durable, so the
  failure is logged and the WAL keeps growing until the next attempt.

### Atomicity

Write to `snapshot-N.tmp`, fsync it, `ATOMIC_MOVE` it to `snapshot-N.snap`, fsync the directory.
A crash leaves either no `snapshot-N.snap` or a complete one; recovery deletes stray `.tmp` files.
The CRC is a second line of defence in case the file is damaged later.

### Compaction and retention

The newest **two** snapshots are kept so recovery can fall back to the older one if the newest is
damaged. I deliberately keep **the WAL after the older snapshot**, not just after the newest one.
If compaction deleted everything up to the newest snapshot (the obvious rule), the fallback would be
useless: the older snapshot plus a WAL that starts later than it ends is a gap, and recovery would
refuse to start. The cost is about two snapshot intervals of WAL on disk instead of one. With only
one snapshot, nothing is deleted yet, because the fallback is then a full replay from seq 1.

Segments are deleted **oldest first**, then the directory is fsynced. A crash in the middle leaves a
contiguous suffix of the log, never a hole.

### Recovery v2

1. Delete `.tmp` files.
2. Load the newest snapshot whose CRC verifies. A snapshot that fails is renamed to `.corrupt`
   (kept for inspection, never loaded again, and not counted by retention) and the next older one is
   tried.
3. Skip segments wholly covered by the snapshot without reading them. They exist only for the
   fallback, and reading them would make recovery slower and fail on damage in data that is no
   longer needed.
4. Replay the remaining segments, applying records with seq > the snapshot's `lastSeq`. The first
   replayed segment must start at or before `lastSeq + 1`; otherwise records are missing and startup
   fails.

### Crash points

`CrashPoints` is a tiny interface the snapshot, compaction and segment-creation code calls at named
steps; it is a no-op in production. `CrashPointTest` arms one point at a time, lets it throw, abandons
the store, reopens the directory and checks every acknowledged write, then checks the recovered
store can take another snapshot. It also asserts that the point actually fired, so a crash point that
is renamed or no longer reached cannot make the test pass by doing nothing. Points:
`snapshot_after_wal_roll`, `after_snapshot_tmp_write`, `before_rename`,
`after_rename_before_dir_fsync`, `during_snapshot_delete`, `during_segment_delete`,
`after_segment_delete`, `wal_segment_before_rename`.

What this simulates is a *process* crash at that step: everything written before it has reached the
OS. It does not simulate losing unsynced data; Phase 7's simulated file system does.

## Phase 4: TCP server and protocol

The protocol is specified in [PROTOCOL.md](PROTOCOL.md).

### Threading model

```
            accept thread                       worker pool (fixed size N, bounded queue Q)
client --> ServerSocket.accept() --execute--> [ worker 1: connection A, loop read/exec/reply ]
                    |                           [ worker 2: connection B ...               ]
                    +-- pool full? --> "ERR server busy", close
```

- **Thread per connection, on a fixed pool.** Each worker owns one connection for its lifetime and
  does blocking reads and writes. It is the simplest model to reason about: per-connection state
  lives on one thread's stack, and the only shared state is the store, which is already
  thread-safe. Its limit is that N bounds concurrent connections; virtual threads (Phase 6 option)
  would lift that without changing the code shape.
- **Backpressure by rejection.** The queue is bounded, and by default its capacity is **0**
  (`SynchronousQueue`): when all N workers are busy, a new connection immediately gets
  `ERR server busy` and is closed. I chose rejection over an unbounded queue because connections
  here are long-lived: a queued connection would sit silently until some other client disconnects,
  which looks like a hang, and an unbounded queue turns overload into unbounded memory and latency.
  An immediate, explicit refusal lets the client back off or go elsewhere. `--queue=Q` allows a
  small burst buffer when connections are short-lived.
- **Limits enforced while reading.** `LineReader` keeps at most `maxLineBytes` of a line in memory
  and fails as soon as a line exceeds it, so a client streaming an endless line costs 70 KiB, not
  unbounded heap. Idle connections are closed by the socket read timeout, so a pile of idle clients
  cannot hold every worker forever.
- **Malformed input never crashes anything.** The parser can only throw `ProtocolException`, which
  becomes `ERR <reason>`. A jqwik property throws random token soup at it, and another feeds random
  bytes through the reader and parser together.

### Acknowledgement semantics

`OK` and `DELETED` are written only after `DurableKvStore.set`/`delete` returned, which is after the
fsync. A client that sees `OK` has a durable write (Guarantee 1). A client whose connection breaks
before it reads the reply does not know: the write may or may not be durable. The crash harness
(Phase 5) models exactly that as "in flight".

### Graceful shutdown

On SIGTERM a JVM shutdown hook runs `KvServer.close()` and then `DurableKvStore.close()`:

1. Close the server socket and join the accept thread: no new connections.
2. Ask every connection to stop. Each handler has a small state machine (idle / busy, guarded by a
   lock): an idle connection, blocked in `read`, has its socket closed immediately; a busy one
   finishes its command, sends the reply, and then closes. Because the handler marks itself busy
   under the same lock *before* executing, there is no window where shutdown closes a socket whose
   command has started but whose reply cannot be sent.
3. Wait up to the grace period (10 s) for workers to finish, then force-close the rest.
4. Close the store: wait for a running snapshot, fsync and close the WAL, release the lock.
5. `Runtime.halt(0)`, because a JVM ended by SIGTERM otherwise exits with status 143 even when the
   shutdown was clean.

Windows has no SIGTERM (`Process.destroy()` is a hard kill there), so the process-level SIGTERM test
runs only on Linux CI; the in-process shutdown test runs everywhere.

### Values on the wire

Values are UTF-8 text because the line is the frame; they cannot contain CR or LF. The store itself
holds bytes, so a length-prefixed binary command would be an additive change.

## Phase 5: Crash-test harness

The harness (`harness/`) runs the real server as a separate JVM, loads it with concurrent clients,
`kill -9`s it at a random moment, restarts it on the same data directory and checks every key. Full
details, the verification model and results are in [CRASH_TESTING.md](CRASH_TESTING.md). The design
decisions:

- **A separate process, killed for real.** An in-process "crash" (throwing, or abandoning objects)
  still lets `finally` blocks and buffered streams run. `Process.destroyForcibly()` is `SIGKILL` on
  Linux and `TerminateProcess` on Windows: none of the server's code runs after it, so the files are
  exactly what a crash leaves.
- **Values identify their writer.** Each value is `<opId>:<crc32c(key|opId)>`, so the harness can
  tell which write produced any value it reads back, and a value for the wrong key, or a mangled
  one, fails its checksum.
- **A real-time model, not "last write wins".** Clients overlap on keys, so two concurrent writes to
  one key may take effect in either order. The verifier records each write's send and reply times
  and rejects a recovered value only if some write to that key that is *known durable*
  (acknowledged, or observed by a client's `GET`) was sent *after* the recovered value's writer
  replied. Writes in flight at the kill never replied, so they are always acceptable.
- **Reads count as evidence.** If a `GET` returned a value, that write must survive the crash too.
  This turns Guarantee 3 (no reads of non-durable data) into something the harness checks.
- **Prove that it can fail.** `--unsafe-buffered-wal` makes the server acknowledge writes that are
  still in a user-space buffer. The harness must report lost writes against it, and CI runs it with
  `--expect-violation` on every push. `--fsync=never` would not work for this: the page cache
  survives a process crash, so `kill -9` cannot see a missing fsync. That gap is what the simulated
  file system in Phase 7 is for.
- **Snapshots and compaction run constantly.** The harness starts the server with a 32 KiB
  snapshot threshold and 16 KiB segments, so most kills land near a snapshot, a rename or a segment
  deletion. In the 500-iteration run, 496 of 500 recoveries started from a snapshot.

**Result:** 500 `kill -9` cycles, 697,462 acknowledged writes verified, 0 violations. The broken
mode is caught in its first or second iteration.

**A finding about the test itself:** `--fsync=never` also passes (0 violations in 50 iterations),
and no run ever produced a torn tail. Both follow from the same fact: the page cache survives a
process kill, so `kill -9` cannot observe missing fsyncs or torn pages. I report that rather than
claim power-loss safety from these runs.

## Phase 6: Benchmarks

The `bench` module has a load generator and a recovery benchmark; methods, tables and analysis are
in [BENCHMARKS.md](BENCHMARKS.md). The decisions:

- **The server runs in its own JVM.** The load generator starts it with `--spawn-server`, so the
  two do not share a heap, GC pauses or JIT warm-up. They do share the laptop's CPU, which the
  write-up states.
- **HdrHistogram, and two loop modes.** Closed-loop clients find maximum throughput but suffer from
  coordinated omission: during a stall they stop sending, so the stall is under-reported. The
  fixed-rate mode measures from each request's *intended* start time instead; the snapshot-pause
  experiment uses it.
- **The generator was tested against itself.** The first fixed-rate run showed a 5 ms median on an
  idle server. `parkNanos` on Windows sleeps a full 15.6 ms timer tick, so requests went out in
  bursts and were charged for the generator's oversleep. Clients now spin for short waits. A
  benchmark tool that measures itself is the easiest way to publish wrong numbers.
- **Zipfian keys** use the YCSB generator (Gray et al.), θ = 0.99. In this design they change
  nothing, which is itself a result: there is no per-key contention to make worse.
- **Every row is reproducible.** `bench/run-benchmarks.sh` runs each experiment and appends to the
  CSVs in `bench/results/`; the machine and the exact settings are recorded next to each table.

**What the numbers showed:** the write path is fsync-bound (about 1,500 writes/s with
`fsync=always`, flat from 1 to 64 clients, against 47,755 ops/s without fsync); the snapshot's
map copy under the writer lock causes 100+ ms latency spikes at 1M keys; and recovery with a
snapshot is a flat ~50 ms while WAL-only recovery grows linearly (3.6 s for 10M records). Group
commit and a cheaper snapshot are the obvious next steps.

## Phase 7: Group commit, power-loss simulation, snapshot pause

### Group commit (`--fsync=batch`)

Phase 6 showed that the write path is fsync-bound: one `force()` per write, about 1,500 writes/s,
no matter how many clients. Group commit makes concurrent writers share an fsync.

- **One commit path for every mode.** `DurableKvStore.commit(List<Write>)` runs under the writer
  lock: assign consecutive seqs, `write()` every record, `sync()` the WAL **once**, then apply the
  records to the map in seq order and release the lock. `fsync=always` calls it with a single write
  on the caller's thread; `fsync=batch` calls it from a committer thread. The correctness argument
  (nothing is applied to the map, and so nothing is visible or acknowledged, before the fsync) is
  therefore made once and holds for both.
- **No timer.** The committer takes the first queued write, drains whatever else is queued (up to
  1,024), and commits it. While one fsync is in progress, new writes pile up and form the next
  batch, so the batch size follows the load: 1 write per fsync with one client, 4 with 8 clients,
  32.6 with 64. A fixed "wait 1 ms to collect a batch" would add latency at low load for nothing.
- **Deletes inside a batch.** `DEL k` writes a record only if `k` exists. Within a batch, presence
  is checked against the batch's own earlier writes first, so `SET k; DEL k` in one batch logs
  both.
- **Failure is all-or-nothing.** If the write or the fsync fails, every write in the batch fails
  and the store stops accepting writes (as before: retrying an fsync after a failure is unsafe).
- **Shutdown.** `close()` stops accepting submissions, lets the committer commit everything already
  queued, then closes the WAL. A lock orders submissions before the stop marker, so no write can be
  enqueued after it and wait forever.

**Result:** at 64 clients, 42,271 ops/s and p99 4.1 ms, against 3,001 ops/s and p99 55 ms with
`fsync=always`: **14× the throughput at a 13× lower p99, with the same guarantees.** At one client
there is nothing to batch, and it matches `always`. Details in
[BENCHMARKS.md](BENCHMARKS.md#group-commit---fsyncbatch).

### Simulated file system for power loss

`kill -9` cannot see a missing fsync, because the page cache survives the process (Phase 5 showed
`fsync=never` passing). To test power loss:

- **`FileIO`** is a small interface for every file operation the engine does (open, list, size,
  delete, atomic move, directory fsync, directory lock). The WAL, snapshot, compaction and recovery
  code call it instead of `Files`/`FileChannel`. Production uses `FileIO.real()`.
- **`SimulatedFileSystem`** (test code) keeps, for each file, the bytes the process sees and the
  bytes made durable by `force()`; and for each directory, its live entries and the entries made
  durable by a directory fsync. That is the strict POSIX contract. `crash()` reverts every file and
  directory to its durable state, optionally keeping a random prefix of an unsynced append (a torn
  page), and kills the old process: every later call through its `FileIO` or its open channels
  throws. `crashAtMutation(n)` cuts power at the n-th mutating call.
- **`PowerLossTest`** runs random writes, deletes and snapshots (with compaction) on 1 KiB segments,
  cuts power at a random file operation, sometimes again in the middle of recovery, and after
  every restart checks each key against a model: it must hold the last acknowledged value, or the
  value of the single write that was in flight. It also checks that a write that failed because of
  the crash was never visible. 400 seeds × 6 power losses, for `fsync=always` and `fsync=batch`.
- **Controls that must fail.** The same test with directory fsyncs removed (a `FileIO` decorator)
  loses acknowledged writes in all 400 seeds, and with `fsync=never` in 398 of 400. Both would pass
  the `kill -9` harness.

Simplifications, stated in the class: directories themselves are durable as soon as they are
created, unsynced data is lost or kept as a prefix but never reordered within a file, and metadata
other than the size is not modelled.

### Snapshot pause

The snapshot copied the whole map under the writer lock: an O(n) stall for every writer, visible as
100–130 ms latency spikes at 1M keys. Now only the WAL roll happens under the lock, and the map is
copied while writers continue.

The copy is therefore **fuzzy**: a key may hold its value as of the snapshot's `lastSeq` or of a
later write. That is safe because:

1. recovery replays every WAL record after `lastSeq` on top of the snapshot;
2. each record sets or deletes its key's *whole* value, so re-applying a write that the copy
   already contains changes nothing (the records are idempotent), and the last record for a key
   always wins;
3. every value in the map is already durable in the WAL (the map is updated only after the fsync),
   so the records needed to fix up the copy always exist, and compaction never deletes the segment
   after the newest snapshot.

ZooKeeper's fuzzy snapshots rely on the same property. `FuzzySnapshotTest` takes 20 snapshots under
8 concurrent writers on the simulated file system, cuts the power and compares the recovered state
with the acknowledged one; `PowerLossTest` and the crash harness cover it too.

**Result:** at 1M keys and 20,000 ops/s, p99 dropped from 76.7 ms to 11.1 ms and the worst pause
from 130 ms to 33 ms. The remaining 20–33 ms spikes, about one per snapshot, are not attributed
yet; allocating a 1M-entry `HashMap` copy suggests GC, which a GC log would confirm. A
copy-on-write or versioned map would remove the copy entirely, at the cost of a slower write path.

## Interview questions

### Phase 0

**Why no Netty or Spring?** The project is about the storage and concurrency mechanics. A thread
per connection on a bounded pool and a `FileChannel` WAL are simple enough to reason about
completely, which is the point when the main claim is correctness.

**Why separate modules for the harness and benchmarks?** They have different dependencies
(HdrHistogram) and different lifecycles. The harness also has to treat the server as a black box:
it launches it as a separate JVM and kills it, so it must not share in-process state with it.

**Why run CI on Linux when you develop on Windows?** `fsync` on a directory, which makes file
creation and renames durable, cannot be done from Java on Windows. The Linux run is where that code
path is real.

### Phase 1

**Why copy values on both `set` and `get`?** `byte[]` is mutable. Without the copy on `set`, the
caller could mutate a value after it was acknowledged, so memory and the WAL could disagree. Without
the copy on `get`, one reader could corrupt the value every other reader sees.

**Why is the key limit in bytes and not characters?** Storage and the wire protocol deal in bytes.
A 256-character limit would allow up to 1 KiB of UTF-8, so the on-disk key length would depend on
the alphabet. Checking the encoded length makes the bound exact.

**What does the model-based test give you that unit tests don't?** Unit tests check the cases I
thought of. jqwik generates hundreds of random sequences over a deliberately small key space, so
overwrites, deletes of missing keys and delete-then-set happen constantly, and it shrinks any
failure to a minimal sequence. The same model is reused for the durable store, with reopen steps.

**Is `ConcurrentHashMap` enough for thread safety here?** For a single-key API, yes: each
`get`/`put`/`remove` is atomic. There are no multi-key operations, so no lock is needed for the
in-memory store. The durable store adds a lock only to order WAL appends.

### Phase 2

**Why fsync before updating the map, not after?** If the map were updated first, a concurrent
reader could see the value, act on it, and then a crash could erase it: a read of data that never
existed as far as the durable state is concerned. Updating after `force()` means visible implies
durable, so readers need no locks.

**How do you tell a torn write from corruption?** A torn write can only be at the end of the
newest segment, and nothing valid can follow it, because appends are sequential and each is forced
before the next starts. So recovery scans forward from a bad record for any valid record with a
higher seq. If there is one, acknowledged data is damaged and startup fails; if not, the tail is
truncated. Scanning every offset, not just following the length field, is needed because the
length itself may be what is damaged.

**What happens if `fsync` returns an error?** The store stops accepting writes until it is
reopened. Linux may drop the dirty pages after a failed writeback and mark them clean, so retrying
`fsync` can report success while the data is gone. Postgres learned this in 2018 and now panics on
fsync failure. Re-reading the log on restart is the only state you can trust.

**Why does the directory need an fsync?** A file's name lives in its parent directory. Fsyncing
the file flushes its data and inode, but not necessarily the directory entry, so after a power
loss a newly created segment could be missing even though its contents were flushed. Java can't
open directories on Windows, so that call is a no-op there, and the Linux CI run covers it.

**What does the truncate-at-every-offset test prove, and what doesn't it?** It proves that for any
prefix of the final segment, which is exactly what a process crash mid-append can leave behind,
recovery produces precisely the complete records and nothing else. It does not model the page
cache losing unsynced data or reordering writes; that is what the simulated file system in Phase 7
is for.

### Phase 3

**Why roll the WAL at the moment of the snapshot?** It turns the snapshot's `lastSeq` into a segment
boundary. Everything before the boundary can then be deleted by deleting whole files, which is
cheap and atomic per file. Without the roll, compaction would have to rewrite the segment that
straddles the boundary.

**How do you get a consistent snapshot without stopping the world for the whole write?** Only the
copy happens under the writer lock; serializing and fsyncing the file happens afterwards. Because
values are immutable once stored, a shallow `HashMap` copy is enough. The remaining pause is O(n)
in the number of keys, and Phase 6 measures it. A copy-on-write or versioned map could remove it.

**Why keep two snapshots, and why does that change what you can delete from the WAL?** A second
snapshot is only useful as a fallback if the WAL after it still exists. So the deletion horizon is
the *older* retained snapshot, not the newest. I tested the fallback by corrupting the newest
snapshot and checking that recovery uses the older one and replays the WAL from there.

**What happens if the process dies halfway through deleting old segments?** Segments are deleted
oldest first, so the survivors are still a contiguous run of the log that starts at or before the
older snapshot's `lastSeq + 1`. `CrashPointTest` covers that point (`during_segment_delete`).

**Why rename instead of writing the snapshot in place?** A rename within one directory is atomic on
POSIX and NTFS, so readers see either the old name set or the new one. Writing in place could leave
a half-written file under the real name. The `.tmp` file is fsynced before the rename, so the rename
can't expose a file whose contents are not yet durable, and the directory is fsynced after it so
the rename itself is durable.

### Phase 4

**Why reject connections instead of queueing them?** With thread-per-connection, a connection
occupies a worker until the client leaves. A queued connection would wait silently, possibly for
minutes, and an unbounded queue converts overload into unbounded latency and memory. Rejecting with
`ERR server busy` makes overload visible and cheap, and lets the client retry with backoff.

**How do you stop a client from exhausting memory with one huge line?** The line reader enforces
the limit as bytes arrive. It never buffers more than the limit for one line and fails as soon as a
line exceeds it, instead of reading the whole line and checking its length afterwards.

**What does a client know if the connection drops after it sent `SET`?** Nothing: the write may or
may not be durable. That is inherent to any request/response protocol without idempotency keys, and
it is why the crash harness treats such writes as "in flight", allowed to be present or absent.

**How does graceful shutdown avoid cutting off a command mid-way?** Each connection marks itself
busy under a lock before executing a command, and shutdown checks that flag under the same lock. Idle
connections are closed immediately, busy ones finish and reply first. A grace period bounds how long
shutdown can be held up.

**Why thread-per-connection rather than NIO?** It's the simplest correct model, and the bottleneck
is the fsync, not the threads. NIO would add a state machine per connection to save threads; with
JDK 21 virtual threads, the same blocking code could scale to many more connections without that.

### Phase 5

**How do you verify correctness when several clients write the same key at once?** Record when each
write was sent and when its reply arrived. A recovered value is wrong only if a write to that key
that is known durable was *sent after* the recovered value's writer *replied*: then the order is
forced and the later write was lost. Writes that overlap in time may land in either order, and
writes in flight at the kill are always acceptable.

**How do you know the harness can catch anything?** I built a deliberately broken mode that
acknowledges writes still sitting in a user-space buffer, and the harness reports more than a
hundred lost writes within one or two iterations. CI runs that check on every push with
`--expect-violation`, so if the checker ever goes blind, the build breaks.

**Your harness passes with fsync turned off. Doesn't that make it useless?** It makes it honest
about its scope. `kill -9` ends the process, but the kernel's page cache survives and flushes later,
so a process crash cannot show a missing fsync. The harness proves the *ordering* and the recovery
logic; power-loss behaviour needs a different tool, which is the simulated file system that drops
unsynced data.

**Why count reads as evidence of durability?** If a client saw a value, the store must never later
"forget" it. Marking read values as durable lets the harness check Guarantee 3, no phantom reads,
and not only lost acknowledgements.

**Why run the server as a separate process rather than simulate the crash in-process?** An
in-process crash still runs `finally` blocks, shutdown hooks and stream flushes, which can hide
exactly the bugs you are looking for. `SIGKILL` and `TerminateProcess` run nothing.

### Phase 6

**What is coordinated omission, and how did you avoid it?** A closed-loop client waits for each
reply before sending the next request, so when the server stalls for 100 ms, the client simply
sends nothing, and the 100 ms of requests that real users would have queued are never measured.
The fixed-rate mode gives each request an intended start time on a fixed schedule and measures
latency from that time, so a stall is charged to every request that should have been sent during
it.

**Why doesn't throughput grow with more clients when fsync is on?** Every write holds the writer
lock across its own fsync, so writes are fully serialized at one fsync each, about 0.66 ms on this
drive. Extra clients only lengthen the queue: p99 grows from 0.9 ms to 76 ms between 1 and 64
clients while throughput stays at ~3,000 ops/s. That is the textbook case for group commit.

**Why did a 95%-read workload only reach 27k ops/s when reads are lock-free?** Because the clients
are closed-loop: each one blocks on its occasional write, and the writes are serialized at the
fsync rate. 27,492 × 5% is ~1,375 writes/s, the same fsync-bound write rate as the 50/50 run. So
total throughput ≈ fsync rate ÷ write fraction.

**How would you make recovery faster than 3.6 s for 10M records?** Snapshot more often: with a
recent snapshot, recovery was ~50 ms regardless of history, because it replays only the records
after it. Beyond that: read segments with large sequential reads (already done), parallelize CRC
checking across segments, or keep data on disk (an LSM tree) so that recovery only rebuilds the
memtable.

**How do you know your benchmark tool is right?** I don't trust it by default. Its first
fixed-rate result was impossible (a 5 ms median on an idle server), and the cause was the
generator's own sleeping on Windows. I measured `parkNanos` directly, fixed it, discarded the run
and documented it. Checking that results are physically plausible (here: throughput × write
fraction = fsync rate) catches most such bugs.

### Phase 7

**How does group commit keep the guarantees of fsync-per-write?** Both modes use the same commit
function: under the writer lock it logs the batch, fsyncs once, and only then applies the batch to
the map and completes the writers' futures. Nothing is acknowledged or visible before its fsync
returns, whether the batch has one write or a thousand. If the fsync fails, every write in the
batch fails and the store stops taking writes.

**Why not wait a millisecond to gather a bigger batch?** Because the fsync itself is the wait.
While one batch is being forced, the next one fills up in the queue. With one client that gives
batches of one and no added latency; with 64 clients it gave 32.6 writes per fsync. A timer would
only add latency at low load.

**What can a simulated file system catch that `kill -9` can't?** Anything that depends on what
reaches the disk rather than the kernel: a missing `fsync`, a missing directory `fsync` after
creating or renaming a file, or a torn page at the end of a log. Removing the directory fsyncs
makes the store lose acknowledged writes in every one of 400 simulated runs, yet it would pass
every `kill -9` test, because the page cache and the directory cache both survive a process
crash.

**Is it safe that a snapshot contains writes newer than its sequence number?** Yes, here. Recovery
replays every record after the snapshot's seq, each record overwrites or deletes a key's whole
value (no increments or appends), and every value in the map is already in the WAL. So for every
key, the last write wins whether or not the snapshot already had it. With non-idempotent
operations, such as `INCR`, a fuzzy snapshot would double-apply and would need a consistent
point-in-time copy instead.

**Why test the tests?** A durability test that never fails proves nothing. Each checker here has a
control that must fail: the crash harness against a deliberately buffered WAL, and the power-loss
test against a store with no directory fsyncs and with `fsync=never`. They are part of the build,
so if a checker silently stops detecting anything, CI goes red.

