package io.github.patelanuj7.keyvaluestore.snapshot;

import io.github.patelanuj7.keyvaluestore.io.CrashPoints;
import io.github.patelanuj7.keyvaluestore.io.FileSync;
import io.github.patelanuj7.keyvaluestore.wal.WalSegments;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Deletes snapshots and WAL segments that recovery can no longer need.
 *
 * <p>The newest {@value #SNAPSHOTS_TO_KEEP} snapshots are kept so that recovery can fall back to
 * the older one if the newest fails verification. That fallback only works if the WAL after the
 * <em>older</em> snapshot still exists, so WAL segments are deleted only when every record in them
 * is covered by the oldest retained snapshot. With a single snapshot, the fallback is a full replay
 * from seq 1, so no segment is deleted yet.
 *
 * <p>Segments are deleted oldest first. A crash part-way through therefore leaves a contiguous
 * suffix of the log, never a gap.
 */
public final class Compactor {

  /** Number of snapshots retained. */
  public static final int SNAPSHOTS_TO_KEEP = 2;

  private Compactor() {}

  /** What a compaction pass removed. */
  public record Result(int snapshotsDeleted, int segmentsDeleted, long walBytesDeleted) {}

  /** Deletes unneeded snapshots and WAL segments in {@code dir}, then fsyncs the directory. */
  public static Result compact(Path dir, CrashPoints crashPoints) throws IOException {
    List<Snapshots.SnapshotFile> snapshots = Snapshots.listNewestFirst(dir);
    int snapshotsDeleted = 0;
    for (int i = SNAPSHOTS_TO_KEEP; i < snapshots.size(); i++) {
      Files.delete(snapshots.get(i).path());
      snapshotsDeleted++;
      if (snapshotsDeleted == 1) {
        crashPoints.hit(CrashPoints.DURING_SNAPSHOT_DELETE);
      }
    }

    long horizon =
        snapshots.size() >= SNAPSHOTS_TO_KEEP ? snapshots.get(SNAPSHOTS_TO_KEEP - 1).lastSeq() : 0;
    List<WalSegments.SegmentFile> segments = WalSegments.list(dir);
    int segmentsDeleted = 0;
    long bytesDeleted = 0;
    // Segment i holds seqs [start(i), start(i+1) - 1]; it is covered if start(i+1) <= horizon + 1.
    // The newest segment is never deleted: it is the one being appended to.
    for (int i = 0; i + 1 < segments.size(); i++) {
      if (segments.get(i + 1).startSeq() > horizon + 1) {
        break;
      }
      Path segment = segments.get(i).path();
      long size = Files.size(segment);
      Files.delete(segment);
      bytesDeleted += size;
      segmentsDeleted++;
      if (segmentsDeleted == 1) {
        crashPoints.hit(CrashPoints.DURING_SEGMENT_DELETE);
      }
    }
    crashPoints.hit(CrashPoints.AFTER_SEGMENT_DELETE);
    if (snapshotsDeleted > 0 || segmentsDeleted > 0) {
      FileSync.fsyncDirectory(dir);
    }
    return new Result(snapshotsDeleted, segmentsDeleted, bytesDeleted);
  }
}
