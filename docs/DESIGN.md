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
