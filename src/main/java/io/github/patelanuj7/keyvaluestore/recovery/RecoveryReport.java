package io.github.patelanuj7.keyvaluestore.recovery;

import java.time.Duration;

/**
 * What recovery did when a store was opened.
 *
 * @param segmentsReplayed WAL segments read
 * @param recordsReplayed WAL records applied to the in-memory map
 * @param bytesTruncated bytes of torn tail removed from the newest segment (0 after a clean
 *     shutdown)
 * @param lastSeq seq of the last durable write, or 0 for an empty store
 * @param duration wall-clock time spent recovering
 */
public record RecoveryReport(
    int segmentsReplayed,
    long recordsReplayed,
    long bytesTruncated,
    long lastSeq,
    Duration duration) {

  @Override
  public String toString() {
    return "recovered %d records from %d segments up to seq %d in %d ms (%d bytes truncated)"
        .formatted(recordsReplayed, segmentsReplayed, lastSeq, duration.toMillis(), bytesTruncated);
  }
}
