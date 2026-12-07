package io.github.patelanuj7.keyvaluestore.recovery;

import io.github.patelanuj7.keyvaluestore.io.FileSync;
import io.github.patelanuj7.keyvaluestore.store.CorruptLogException;
import io.github.patelanuj7.keyvaluestore.wal.WalRecord;
import io.github.patelanuj7.keyvaluestore.wal.WalSegmentHeader;
import io.github.patelanuj7.keyvaluestore.wal.WalSegmentReader;
import io.github.patelanuj7.keyvaluestore.wal.WalSegments;
import io.github.patelanuj7.keyvaluestore.wal.WalWriter;
import java.io.IOException;
import java.lang.System.Logger.Level;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;

/**
 * Rebuilds state from the WAL on startup.
 *
 * <p>Rules, in order:
 *
 * <ol>
 *   <li>Leftover {@code wal-*.log.tmp} files are deleted: they are segment creations that never
 *       reached their atomic rename, so they hold no records.
 *   <li>Segments are replayed in start-seq order. Seqs must increase by exactly one across the
 *       whole log, so a missing segment is detected as a gap.
 *   <li>At the tail of the <em>newest</em> segment, a bad record that is not followed by any valid
 *       one is a torn write from an interrupted append. It was never acknowledged (the append had
 *       not returned), so it is logged, the file is truncated to the last good record, and the
 *       truncation is fsynced.
 *   <li>The same in any older segment, or a bad record followed by valid ones, throws {@link
 *       CorruptLogException}: those bytes were durable and acknowledged, and skipping them would
 *       silently lose writes.
 * </ol>
 */
public final class RecoveryManager {

  private static final System.Logger LOG = System.getLogger(RecoveryManager.class.getName());

  private RecoveryManager() {}

  /**
   * What recovery found in the WAL.
   *
   * @param lastSeq seq of the last valid record, or 0 if there are none
   * @param newestSegment the segment to keep appending to, or {@code null} if none exists
   * @param olderSegmentsBytes total size of all segments before the newest one
   * @param report summary for logging and {@code STATS}
   */
  public record Result(
      long lastSeq,
      WalWriter.Existing newestSegment,
      long olderSegmentsBytes,
      RecoveryReport report) {}

  /**
   * Replays the WAL in {@code dir}, passing every valid record to {@code sink} in seq order.
   *
   * @throws CorruptLogException if the log is damaged anywhere other than the newest segment's tail
   */
  public static Result recover(Path dir, Consumer<WalRecord> sink) throws IOException {
    long started = System.nanoTime();
    deleteTemporarySegments(dir);

    List<WalSegments.SegmentFile> segments = WalSegments.list(dir);
    long lastSeq = 0;
    long records = 0;
    long truncated = 0;
    long olderBytes = 0;
    int replayed = 0;
    WalWriter.Existing newest = null;

    for (int i = 0; i < segments.size(); i++) {
      WalSegments.SegmentFile segment = segments.get(i);
      Path path = segment.path();
      boolean isNewest = i == segments.size() - 1;
      long size = Files.size(path);

      if (size < WalSegmentHeader.BYTES) {
        // Segments are created by atomic rename after their header is fsynced, so a short one
        // can only come from damage. A short newest segment holds no records, so dropping it
        // loses nothing; anywhere else it means records are missing.
        if (!isNewest) {
          throw new CorruptLogException(path, 0, "segment shorter than its header");
        }
        LOG.log(Level.WARNING, "deleting newest WAL segment {0}: only {1} bytes", path, size);
        Files.delete(path);
        FileSync.fsyncDirectory(dir);
        truncated += size;
        break;
      }

      WalSegmentReader.Scan scan = WalSegmentReader.scan(path, sink);
      if (scan.startSeq() != lastSeq + 1) {
        throw new CorruptLogException(
            path,
            0,
            "segment starts at seq %d but the log so far ends at %d"
                .formatted(scan.startSeq(), lastSeq));
      }
      if (scan.torn()) {
        if (!isNewest) {
          throw new CorruptLogException(
              path, scan.validLength(), "bad record in a non-final segment: " + scan.tornReason());
        }
        long lost = scan.fileLength() - scan.validLength();
        LOG.log(
            Level.WARNING,
            "torn write at the tail of {0}: truncating {1} bytes at offset {2} ({3})",
            path,
            lost,
            scan.validLength(),
            scan.tornReason());
        FileSync.truncate(path, scan.validLength());
        truncated += lost;
      }

      lastSeq = scan.lastSeq();
      records += scan.records();
      replayed++;
      if (isNewest) {
        newest = new WalWriter.Existing(path, scan.startSeq(), scan.records() > 0);
      } else {
        olderBytes += scan.fileLength();
      }
    }

    RecoveryReport report =
        new RecoveryReport(
            replayed, records, truncated, lastSeq, Duration.ofNanos(System.nanoTime() - started));
    return new Result(lastSeq, newest, olderBytes, report);
  }

  private static void deleteTemporarySegments(Path dir) throws IOException {
    List<Path> leftovers = WalSegments.listTemporary(dir);
    for (Path tmp : leftovers) {
      LOG.log(Level.INFO, "deleting unfinished segment {0}", tmp);
      Files.delete(tmp);
    }
    if (!leftovers.isEmpty()) {
      FileSync.fsyncDirectory(dir);
    }
  }
}
