# Design

This document records the design decisions behind keyvaluestore, phase by phase, and why
they were made.

## Guarantees

These are the contract the whole project is built around. Each one is enforced by tests, listed
next to it.

1. **Durability.** If a client received `OK` for `SET`/`DEL`, that write survives a process crash
   (`kill -9`) at any moment. *Tests:* `DurableKvStoreTest`, `TruncateAtEveryOffsetTest`.
2. **Read-your-acknowledged-writes.** After restart, `GET` returns the value of the last
   acknowledged write to that key, or a later one that was in flight at crash time, never an older
   one. *Tests:* `TruncateAtEveryOffsetTest`, `DurableKvStorePropertyTest`.
3. **No phantom reads of non-durable data.** A value becomes visible to readers only once it is
   durable, so a client can never read a value that then disappears after a crash. *Enforced by
   construction* (the map is updated after `force()`), see "Write path" below.
4. **Torn-write tolerance.** A partially written record at the WAL tail is detected (length + CRC)
   and truncated on recovery. Corruption anywhere other than the tail stops startup with a clear
   error and is never silently skipped. *Tests:* `TruncateAtEveryOffsetTest`, `BitFlipTest`,
   `RecoveryManagerTest`.
5. **Atomic snapshots.** A crash during snapshotting leaves either the old snapshot or the new one,
   never a partial one. *(Phase 3.)*

**Limits.** `kill -9` tests *process* crashes: the OS page cache survives them, so on its own it
does not prove power-loss safety. Single node only. Values are held in memory, so the dataset must
fit in RAM.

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
