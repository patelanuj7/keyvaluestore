# keyvaluestore

[![CI](https://github.com/patelanuj7/keyvaluestore/actions/workflows/ci.yml/badge.svg)](https://github.com/patelanuj7/keyvaluestore/actions/workflows/ci.yml)

A durable key-value store in plain Java 21: write-ahead log, crash recovery, snapshots and
compaction, a TCP server, and a crash-test harness that `kill -9`s it to prove that
acknowledged writes are never lost.

**Survives 500 `kill -9` crash cycles with 0 lost acknowledged writes** (697,462 writes verified,
recovery p99 150 ms; [details](docs/CRASH_TESTING.md)).

> **Status:** work in progress. The durable store (WAL, crash recovery, snapshots and log
> compaction) and the TCP server are done; see [docs/DESIGN.md](docs/DESIGN.md).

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

The protocol is described in [docs/PROTOCOL.md](docs/PROTOCOL.md). Server options:

| Flag | Default | |
|---|---|---|
| `--port` | 7379 | 0 picks a free port |
| `--data-dir` | `data` | |
| `--threads` | 64 | max concurrent connections |
| `--queue` | 0 | connections that may wait for a worker before `ERR server busy` |
| `--fsync` | `always` | `never` is for benchmarks only and loses data on power failure |
| `--snapshot-threshold-bytes` | 64 MiB | WAL growth that triggers a background snapshot |

## License

MIT, see [LICENSE](LICENSE).
