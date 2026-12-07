package io.github.patelanuj7.keyvaluestore.wal;

import io.github.patelanuj7.keyvaluestore.io.CrashPoints;
import io.github.patelanuj7.keyvaluestore.io.FileSync;
import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Appends records to the newest WAL segment and rolls over to a new segment at a size threshold.
 *
 * <p><b>Not thread-safe.</b> The caller serializes all calls (the store does so under its writer
 * lock), which is also what keeps seqs in file order.
 *
 * <p>New segments are created atomically: the header is written to {@code wal-N.log.tmp} and
 * fsynced, the file is renamed to {@code wal-N.log}, and the directory is fsynced. Recovery
 * therefore never sees a segment with a partially written header; it deletes leftover {@code .tmp}
 * files.
 */
public final class WalWriter implements Closeable {

  private final Path dir;
  private final long segmentBytes;
  private final CrashPoints crashPoints;
  private final boolean forceEachAppend;
  private FileChannel channel;
  private long segmentStartSeq;
  private long position;
  private boolean segmentHasRecords;
  private long closedSegmentsBytes;

  private WalWriter(Path dir, long segmentBytes, CrashPoints crashPoints, boolean forceEachAppend) {
    this.dir = dir;
    this.segmentBytes = segmentBytes;
    this.crashPoints = crashPoints;
    this.forceEachAppend = forceEachAppend;
  }

  /**
   * Opens a writer that appends to the existing segment {@code last} (already validated and
   * truncated by recovery) or, if {@code last} is {@code null}, creates a new segment starting at
   * {@code nextSeq}.
   *
   * @param otherSegmentsBytes total size of the segments before {@code last}, for accounting
   */
  public static WalWriter open(
      Path dir, long segmentBytes, Existing last, long nextSeq, long otherSegmentsBytes)
      throws IOException {
    return open(dir, segmentBytes, last, nextSeq, otherSegmentsBytes, CrashPoints.NONE, true);
  }

  /**
   * As {@link #open(Path, long, Existing, long, long)}, with crash points for tests and a switch to
   * turn off the per-append fsync.
   *
   * @param forceEachAppend if {@code false}, {@link #append} does not fsync and records are durable
   *     only after {@link #roll} or {@link #close}; this breaks the durability guarantee
   */
  public static WalWriter open(
      Path dir,
      long segmentBytes,
      Existing last,
      long nextSeq,
      long otherSegmentsBytes,
      CrashPoints crashPoints,
      boolean forceEachAppend)
      throws IOException {
    if (segmentBytes < WalSegmentHeader.BYTES) {
      throw new IllegalArgumentException("segment size too small: " + segmentBytes);
    }
    WalWriter writer = new WalWriter(dir, segmentBytes, crashPoints, forceEachAppend);
    writer.closedSegmentsBytes = otherSegmentsBytes;
    if (last == null) {
      writer.createSegment(nextSeq);
    } else {
      writer.channel = FileChannel.open(last.path(), StandardOpenOption.WRITE);
      writer.segmentStartSeq = last.startSeq();
      writer.position = writer.channel.size();
      writer.segmentHasRecords = last.hasRecords();
    }
    return writer;
  }

  /** The newest segment as recovery left it. */
  public record Existing(Path path, long startSeq, boolean hasRecords) {}

  /**
   * Appends {@code record} and forces it to stable storage. Returns only after the record is
   * durable: {@code FileChannel.force(false)}, which is {@code fdatasync} on Linux, has completed.
   * If this throws, the file may contain part of the record and the writer must not be used again.
   *
   * @return the number of bytes appended
   */
  public int append(WalRecord record) throws IOException {
    ByteBuffer buf = WalRecordCodec.encode(record);
    if (segmentHasRecords && position + buf.remaining() > segmentBytes) {
      roll(record.seq());
    }
    int length = buf.remaining();
    writeFully(buf);
    if (forceEachAppend) {
      channel.force(false);
    }
    position += length;
    segmentHasRecords = true;
    return length;
  }

  /**
   * Closes the current segment and starts a new one whose first record will be {@code nextSeq}.
   * Does nothing if the current segment has no records yet.
   */
  public void roll(long nextSeq) throws IOException {
    if (!segmentHasRecords) {
      return;
    }
    channel.force(true);
    channel.close();
    closedSegmentsBytes += position;
    createSegment(nextSeq);
  }

  /** Total bytes in all segments this writer knows about, including headers. */
  public long totalBytes() {
    return closedSegmentsBytes + position;
  }

  /** Records that compaction deleted {@code bytes} worth of old segments. */
  public void forgetDeletedBytes(long bytes) {
    closedSegmentsBytes -= bytes;
  }

  /** Start seq of the segment currently being appended to. */
  public long currentSegmentStartSeq() {
    return segmentStartSeq;
  }

  @Override
  public void close() throws IOException {
    if (channel != null && channel.isOpen()) {
      try {
        channel.force(true);
      } finally {
        channel.close();
      }
    }
  }

  private void createSegment(long startSeq) throws IOException {
    Path target = dir.resolve(WalSegments.fileName(startSeq));
    Path tmp = dir.resolve(WalSegments.fileName(startSeq) + WalSegments.TMP_SUFFIX);
    try (FileChannel ch =
        FileChannel.open(
            tmp,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE)) {
      ByteBuffer header = new WalSegmentHeader(startSeq).encode();
      while (header.hasRemaining()) {
        ch.write(header);
      }
      ch.force(true);
    }
    crashPoints.hit(CrashPoints.WAL_SEGMENT_BEFORE_RENAME);
    FileSync.atomicMove(tmp, target);
    FileSync.fsyncDirectory(dir);
    channel = FileChannel.open(target, StandardOpenOption.WRITE);
    segmentStartSeq = startSeq;
    position = Files.size(target);
    segmentHasRecords = false;
  }

  private void writeFully(ByteBuffer buf) throws IOException {
    long at = position;
    while (buf.hasRemaining()) {
      at += channel.write(buf, at);
    }
  }
}
