#!/usr/bin/env bash
# Runs every experiment in docs/BENCHMARKS.md and writes summary CSVs to bench/results/.
#
# Usage (from the repository root, in bash or Git Bash):
#   bench/run-benchmarks.sh [throughput|mix|snapshot-pause|recovery|all] [fsync modes...]
# Example:
#   bench/run-benchmarks.sh throughput always never
#
# Uses $JAVA_HOME/bin/java if JAVA_HOME is set, else java on PATH (must be 21+).
set -euo pipefail

cd "$(dirname "$0")/.."
experiment="${1:-all}"
shift || true
modes=("$@")
if [ ${#modes[@]} -eq 0 ]; then
  modes=(always never)
fi

if [ -n "${JAVA_HOME:-}" ]; then
  java="$JAVA_HOME/bin/java"
else
  java=java
fi
case "$(uname -s)" in
  MINGW* | MSYS* | CYGWIN*) gradle=./gradlew.bat ;;
  *) gradle=./gradlew ;;
esac

"$gradle" -q :bench:installDist
cp="bench/build/install/bench/lib/*"
results=bench/results
mkdir -p "$results"

load() {
  "$java" -Xmx2g -cp "$cp" io.github.patelanuj7.keyvaluestore.bench.LoadGenerator \
    --spawn-server --data-dir build/bench-data "$@"
}

throughput() {
  # Experiment 1: fsync mode x client count, 50/50 read/write, closed loop (max throughput).
  for mode in "${modes[@]}"; do
    for clients in 1 8 64; do
      load --label "fsync-$mode-c$clients" --clients "$clients" --duration-s 30 --warmup-s 5 \
        --read-ratio 0.5 --keys 100000 --preload --server-arg "--fsync=$mode" \
        --csv "$results/throughput.csv"
    done
  done
}

mix() {
  # Experiment 2: read-heavy vs write-heavy at 8 clients, fsync=always.
  for ratio in 0.95 0.5; do
    for dist in uniform zipfian; do
      load --label "mix-r$ratio-$dist" --clients 8 --duration-s 30 --warmup-s 5 \
        --read-ratio "$ratio" --distribution "$dist" --keys 100000 --preload \
        --server-arg "--fsync=always" --csv "$results/mix.csv"
    done
  done
}

snapshot_pause() {
  # Experiment 3: latency over time while snapshots copy a 1M-key map. Fixed rate, so a stall
  # shows up as queued requests (no coordinated omission). fsync=never isolates the copy pause
  # from fsync latency; a small threshold makes a snapshot start every few seconds.
  local tag="${SNAPSHOT_TAG:-baseline}"
  # 4 clients: in fixed-rate mode each client thread spins between requests (see LoadGenerator).
  load --label "snapshot-pause-$tag" --clients 4 --duration-s 60 --warmup-s 5 --rate 20000 \
    --read-ratio 0.5 --keys 1000000 --preload \
    --server-arg "--fsync=never" --server-arg "--snapshot-threshold-bytes=16777216" \
    --csv "$results/snapshot-pause.csv" --timeline-csv "$results/snapshot-pause-$tag-timeline.csv"
}

recovery() {
  # Experiment 4: recovery time vs WAL size, with and without a snapshot.
  "$java" -Xmx6g -cp "$cp" io.github.patelanuj7.keyvaluestore.bench.RecoveryBenchmark \
    --records 100000,1000000,10000000 --keys 100000 --value-size 100 --repeats 5 \
    --dir build/recovery-bench --csv "$results/recovery.csv"
}

case "$experiment" in
  throughput) throughput ;;
  mix) mix ;;
  snapshot-pause) snapshot_pause ;;
  recovery) recovery ;;
  all) throughput; mix; snapshot_pause; recovery ;;
  *) echo "unknown experiment $experiment" >&2; exit 2 ;;
esac
