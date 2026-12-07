# keyvaluestore

[![CI](https://github.com/patelanuj7/keyvaluestore/actions/workflows/ci.yml/badge.svg)](https://github.com/patelanuj7/keyvaluestore/actions/workflows/ci.yml)

A durable key-value store in plain Java 21: write-ahead log, crash recovery, snapshots and
compaction, a TCP server, and a crash-test harness that `kill -9`s it to prove that
acknowledged writes are never lost.

> **Status:** work in progress. The durable single-node store (WAL, crash recovery, snapshots and
> log compaction) is done; see [docs/DESIGN.md](docs/DESIGN.md).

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

## Build

```sh
./gradlew build        # Linux / macOS
gradlew.bat build      # Windows
```

## License

MIT, see [LICENSE](LICENSE).
