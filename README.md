# keyvaluestore

[![CI](https://github.com/patelanuj7/keyvaluestore/actions/workflows/ci.yml/badge.svg)](https://github.com/patelanuj7/keyvaluestore/actions/workflows/ci.yml)

A durable key-value store in plain Java 21: write-ahead log, crash recovery, snapshots and
compaction, a TCP server, and a crash-test harness that `kill -9`s it to prove that
acknowledged writes are never lost.

**Survives 500 `kill -9` crash cycles with 0 lost acknowledged writes** (697,462 writes verified,
recovery p99 150 ms; [details](docs/CRASH_TESTING.md)).

> **Status:** v1.0: durable single node, server, crash harness and benchmarks. Group commit and
> power-loss simulation are next; see [docs/DESIGN.md](docs/DESIGN.md).

## Guarantees

1. **Durability:** once `SET`/`DEL` returns `OK`, the write survives `kill -9` at any moment.
2. **Read-your-acknowledged-writes:** after restart, a key holds its last acknowledged value (or a
   newer one that was in flight), never an older one.
3. **No phantom reads:** a value is visible to readers only once it is durable.
4. **Torn-write tolerance:** a partial record at the WAL tail is detected (length + CRC32C) and
   truncated; corruption anywhere else stops startup with an error instead of being skipped.
5. **Atomic snapshots:** a crash during a snapshot leaves the old or the new one, never a partial
   one.

`kill -9` tests process crashes, not power loss, and the dataset must fit in RAM. The
[design doc](docs/DESIGN.md#guarantees) says exactly which test enforces which guarantee.

## Quickstart

Requires JDK 21. On Windows use `gradlew.bat` and the `.bat` launchers.

```sh
./gradlew build installDist                   # compile, test, and build the launchers

build/install/keyvaluestore/bin/keyvaluestore --port=7379 --data-dir=data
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

Run the crash harness (it builds and launches the server itself):

```sh
./gradlew :harness:run --args="--iterations 50"
./gradlew :harness:run --args="--iterations 10 --server-arg --unsafe-buffered-wal --expect-violation"
```

Run the benchmarks (each run starts its own server; see [docs/BENCHMARKS.md](docs/BENCHMARKS.md)):

```sh
bench/run-benchmarks.sh throughput always never
./gradlew :bench:run --args="--spawn-server --clients 8 --read-ratio 0.5 --duration-s 10 --preload"
```

The protocol is described in [docs/PROTOCOL.md](docs/PROTOCOL.md). Server options:

| Flag | Default | |
|---|---|---|
| `--port` | 7379 | 0 picks a free port |
| `--data-dir` | `data` | |
| `--threads` | 64 | max concurrent connections |
| `--queue` | 0 | connections that may wait for a worker before `ERR server busy` |
| `--fsync` | `always` | `never` is for benchmarks only and loses data on power failure |
| `--snapshot-threshold-bytes` | 64 MiB | WAL growth that triggers a background snapshot |

## Results

Laptop numbers (Ryzen 7 5800U, NVMe SSD, Windows 10); methods and caveats in
[BENCHMARKS.md](docs/BENCHMARKS.md) and [CRASH_TESTING.md](docs/CRASH_TESTING.md).

| | |
|---|---|
| `kill -9` crash cycles | 500, **0 lost acknowledged writes** (697,462 verified) |
| Throughput, 50% writes, `fsync=always` | ~3,000 ops/s at 1–64 clients (fsync-bound) |
| Throughput, 50% writes, `fsync=never` | 47,755 ops/s at 64 clients |
| Throughput, 95% reads, `fsync=always`, 8 clients | 27,492 ops/s, p99 4.5 ms |
| Recovery, 10M-record WAL / with a snapshot | 3.6 s / ~50 ms |

## License

MIT, see [LICENSE](LICENSE).
