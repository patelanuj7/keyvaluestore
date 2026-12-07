# keyvaluestore

[![CI](https://github.com/patelanuj7/keyvaluestore/actions/workflows/ci.yml/badge.svg)](https://github.com/patelanuj7/keyvaluestore/actions/workflows/ci.yml)

A durable key-value store in plain Java 21: write-ahead log, crash recovery, snapshots and
compaction, a TCP server, and a crash-test harness that `kill -9`s it to prove that
acknowledged writes are never lost.

> **Status:** work in progress.

## Build

```sh
./gradlew build        # Linux / macOS
gradlew.bat build      # Windows
```

## License

MIT, see [LICENSE](LICENSE).
