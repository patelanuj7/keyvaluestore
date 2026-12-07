package io.github.patelanuj7.keyvaluestore.recovery;

import java.time.Duration;

/**
 * What recovery did when a store was opened.
 *
 * @param snapshotLastSeq last seq of the snapshot that was loaded, or 0 if none was
 * @param snapshotEntries entries loaded from that snapshot
 * @param corruptSnapshots newer snapshots that failed verification and were set aside
 * @param segmentsReplayed WAL segments read
 * @param recordsReplayed WAL records applied on top of the snapshot
 * @param bytesTruncated bytes of torn tail removed from the newest segment (0 after a clean
 *     shutdown)
 * @param lastSeq seq of the last durable write, or 0 for an empty store
 * @param duration wall-clock time spent recovering
 */
public record RecoveryReport(
    long snapshotLastSeq,
    long snapshotEntries,
    int corruptSnapshots,
    int segmentsReplayed,
    long recordsReplayed,
    long bytesTruncated,
    long lastSeq,
    Duration duration) {

  @Override
  public String toString() {
    return ("recovered to seq %d in %d ms: snapshot at seq %d (%d entries), %d WAL records from %d"
            + " segments, %d bytes truncated, %d corrupt snapshots skipped")
        .formatted(
            lastSeq,
            duration.toMillis(),
            snapshotLastSeq,
            snapshotEntries,
            recordsReplayed,
            segmentsReplayed,
            bytesTruncated,
            corruptSnapshots);
  }
}
