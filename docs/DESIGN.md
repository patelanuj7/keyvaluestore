# Design

This document records the design decisions behind keyvaluestore, phase by phase, and why
they were made.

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
