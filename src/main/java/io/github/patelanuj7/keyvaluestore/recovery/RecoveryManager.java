package io.github.patelanuj7.keyvaluestore.recovery;

import io.github.patelanuj7.keyvaluestore.io.FileSync;
import io.github.patelanuj7.keyvaluestore.snapshot.SnapshotReader;
import io.github.patelanuj7.keyvaluestore.snapshot.Snapshots;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Rebuilds state from the newest valid snapshot plus the WAL on startup.
 *
 * <p>Rules, in order:
 *
 * <ol>
 *   <li>Leftover {@code .tmp} files (snapshots or segments that never reached their atomic rename)
 *       are deleted.
 *   <li>The newest snapshot whose checksum verifies is loaded. A snapshot that fails verification
 *       is renamed to {@code .corrupt} and the next older one is tried. Compaction keeps enough WAL
 *       for this fallback to work.
 *   <li>WAL segments are replayed from the one containing {@code snapshotSeq + 1}; records at or
 *       below the snapshot's seq are skipped, and older segments are not read at all. Seqs must
 *       continue without gaps.
 *   <li>At the tail of the <em>newest</em> segment, a bad record that is not followed by any valid
 *       one is a torn write from an interrupted append. It was never acknowledged, so it is logged,
 *       the file is truncated to the last good record, and the truncation is fsynced.
 *   <li>The same in any older segment, or a bad record followed by valid ones, throws {@link
 *       CorruptLogException}: those bytes were durable and acknowledged, and skipping them would
 *       silently lose writes.
 * </ol>
 */
public final class RecoveryManager {

  private static final System.Logger LOG = System.getLogger(RecoveryManager.class.getName());

  private RecoveryManager() {}

  /**
   * What recovery found.
   *
   * @param lastSeq seq of the last durable write, or 0 if there are none
   * @param newestSegment the segment to keep appending to, or {@code null} to start a new one
   * @param olderSegmentsBytes total size of all segments before the newest one
   * @param walBytesSinceSnapshot approximate WAL bytes written after the loaded snapshot
   * @param report summary for logging and {@code STATS}
   */
  public record Result(
      long lastSeq,
      WalWriter.Existing newestSegment,
      long olderSegmentsBytes,
      long walBytesSinceSnapshot,
      RecoveryReport report) {}

  /**
   * Recovers the state in {@code dir} into {@code map}, which must be empty.
   *
   * @throws CorruptLogException if the data is damaged in a way a crash cannot explain
   */
  public static Result recover(Path dir, Map<String, byte[]> map) throws IOException {
    long started = System.nanoTime();
    deleteTemporaryFiles(dir);

    int corruptSnapshots = 0;
    long snapshotSeq = 0;
    for (Snapshots.SnapshotFile snapshot : Snapshots.listNewestFirst(dir)) {
      try {
        snapshotSeq = SnapshotReader.readInto(snapshot.path(), map);
        break;
      } catch (CorruptLogException e) {
        map.clear();
        corruptSnapshots++;
        Path aside = dir.resolve(Snapshots.corruptFileName(snapshot.lastSeq()));
        LOG.log(Level.ERROR, "snapshot failed verification, moving it to " + aside, e);
        FileSync.atomicMove(snapshot.path(), aside);
        FileSync.fsyncDirectory(dir);
      }
    }
    long snapshotEntries = map.size();

    WalReplay wal = replayWal(dir, snapshotSeq, map);
    long lastSeq = Math.max(snapshotSeq, wal.lastSeq);
    WalWriter.Existing newest = wal.newest;
    long olderBytes = wal.olderBytes;
    if (newest != null && wal.lastSeq < snapshotSeq) {
      // The WAL ends before the snapshot does (possible only if its tail was truncated). Appending
      // seq snapshotSeq + 1 to that segment would leave a gap inside it, so start a new segment.
      olderBytes += Files.size(newest.path());
      newest = null;
    }

    RecoveryReport report =
        new RecoveryReport(
            snapshotSeq,
            snapshotEntries,
            corruptSnapshots,
            wal.segmentsReplayed,
            wal.records,
            wal.truncated,
            lastSeq,
            Duration.ofNanos(System.nanoTime() - started));
    return new Result(lastSeq, newest, olderBytes, wal.bytesReplayed, report);
  }

  private static final class WalReplay {
    long lastSeq;
    long records;
    long truncated;
    long olderBytes;
    long bytesReplayed;
    int segmentsReplayed;
    WalWriter.Existing newest;
  }

  private static WalReplay replayWal(Path dir, long snapshotSeq, Map<String, byte[]> map)
      throws IOException {
    List<WalSegments.SegmentFile> segments = new ArrayList<>(WalSegments.list(dir));
    WalReplay out = new WalReplay();

    // Segments wholly covered by the snapshot are kept only as a fallback; skip them.
    int first = 0;
    while (first + 1 < segments.size() && segments.get(first + 1).startSeq() <= snapshotSeq + 1) {
      out.olderBytes += Files.size(segments.get(first).path());
      first++;
    }
    if (!segments.isEmpty() && segments.get(first).startSeq() > snapshotSeq + 1) {
      throw new CorruptLogException(
          segments.get(first).path(),
          0,
          "WAL starts at seq %d but the snapshot ends at %d: records are missing"
              .formatted(segments.get(first).startSeq(), snapshotSeq));
    }

    long lastSeq = 0;
    for (int i = first; i < segments.size(); i++) {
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
        out.truncated += size;
        break;
      }

      long[] applied = {0};
      WalSegmentReader.Scan scan =
          WalSegmentReader.scan(
              path,
              record -> {
                if (record.seq() > snapshotSeq) {
                  apply(map, record);
                  applied[0]++;
                }
              });
      long expectedStart = Math.max(lastSeq, snapshotSeq) + 1;
      if (i > first && scan.startSeq() != expectedStart) {
        throw new CorruptLogException(
            path,
            0,
            "segment starts at seq %d but the log so far ends at %d"
                .formatted(scan.startSeq(), expectedStart - 1));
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
        out.truncated += lost;
      }

      lastSeq = scan.lastSeq();
      out.records += applied[0];
      out.segmentsReplayed++;
      out.bytesReplayed += scan.validLength();
      if (isNewest) {
        out.newest = new WalWriter.Existing(path, scan.startSeq(), scan.records() > 0);
      } else {
        out.olderBytes += scan.fileLength();
      }
    }
    out.lastSeq = lastSeq;
    return out;
  }

  private static void apply(Map<String, byte[]> map, WalRecord record) {
    switch (record.type()) {
      case SET -> map.put(record.key(), record.value());
      case DELETE -> map.remove(record.key());
    }
  }

  private static void deleteTemporaryFiles(Path dir) throws IOException {
    List<Path> leftovers = new ArrayList<>(WalSegments.listTemporary(dir));
    leftovers.addAll(Snapshots.listTemporary(dir));
    for (Path tmp : leftovers) {
      LOG.log(Level.INFO, "deleting unfinished file {0}", tmp);
      Files.delete(tmp);
    }
    if (!leftovers.isEmpty()) {
      FileSync.fsyncDirectory(dir);
    }
  }
}
