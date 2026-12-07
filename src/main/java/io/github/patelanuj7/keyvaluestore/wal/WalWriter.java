package io.github.patelanuj7.keyvaluestore.wal;

import io.github.patelanuj7.keyvaluestore.io.CrashPoints;
import io.github.patelanuj7.keyvaluestore.io.FileIO;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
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

  private final FileIO io;
  private final Path dir;
  private final long segmentBytes;
  private final CrashPoints crashPoints;

  /**
   * Records appended but not yet written to the file, in the deliberately broken buffered mode
   * only; {@code null} otherwise. See {@link #enableUnsafeBuffering()}.
   */
  private ByteArrayOutputStream unsafePending;

  private FileChannel channel;
  private long segmentStartSeq;
  private long position;
  private boolean segmentHasRecords;
  private long closedSegmentsBytes;

  private WalWriter(FileIO io, Path dir, long segmentBytes, CrashPoints crashPoints) {
    this.io = io;
    this.dir = dir;
    this.segmentBytes = segmentBytes;
    this.crashPoints = crashPoints;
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
    return open(
        FileIO.real(), dir, segmentBytes, last, nextSeq, otherSegmentsBytes, CrashPoints.NONE);
  }

  /**
   * As {@link #open(Path, long, Existing, long, long)}, through {@code io} and with crash points
   * for tests.
   */
  public static WalWriter open(
      FileIO io,
      Path dir,
      long segmentBytes,
      Existing last,
      long nextSeq,
      long otherSegmentsBytes,
      CrashPoints crashPoints)
      throws IOException {
    if (segmentBytes < WalSegmentHeader.BYTES) {
      throw new IllegalArgumentException("segment size too small: " + segmentBytes);
    }
    WalWriter writer = new WalWriter(io, dir, segmentBytes, crashPoints);
    writer.closedSegmentsBytes = otherSegmentsBytes;
    if (last == null) {
      writer.createSegment(nextSeq);
    } else {
      writer.channel = io.open(last.path(), StandardOpenOption.WRITE);
      writer.segmentStartSeq = last.startSeq();
      writer.position = writer.channel.size();
      writer.segmentHasRecords = last.hasRecords();
    }
    return writer;
  }

  /**
   * <b>Deliberately breaks durability</b>, to prove the crash harness can detect lost writes.
   * {@link #append} then copies records into a user-space buffer and returns at once; the buffer is
   * written to the file only when it reaches 32 KiB, on {@link #roll} and on {@link #close}. A
   * {@code kill -9} loses everything still in the buffer, although it was acknowledged. Never
   * enable this outside that test.
   */
  public void enableUnsafeBuffering() {
    unsafePending = new ByteArrayOutputStream();
  }

  private static final int UNSAFE_BUFFER_FLUSH_BYTES = 32 * 1024;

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
    int length = write(record);
    sync();
    return length;
  }

  /**
   * Appends {@code record} <em>without</em> forcing it to disk: it is durable only after a later
   * {@link #sync}, {@link #roll} or {@link #close}. Group commit uses this to write a batch of
   * records and then pay for a single fsync. If this throws, the writer must not be used again.
   *
   * @return the number of bytes appended
   */
  public int write(WalRecord record) throws IOException {
    ByteBuffer buf = WalRecordCodec.encode(record);
    if (segmentHasRecords && position + buf.remaining() > segmentBytes) {
      roll(record.seq());
    }
    int length = buf.remaining();
    if (unsafePending != null) {
      unsafePending.write(buf.array(), 0, length);
      position += length;
      segmentHasRecords = true;
      if (unsafePending.size() >= UNSAFE_BUFFER_FLUSH_BYTES) {
        flushUnsafePending();
      }
      return length;
    }
    writeFully(buf, position);
    position += length;
    segmentHasRecords = true;
    return length;
  }

  /**
   * Forces every record written so far to stable storage with {@code FileChannel.force(false)},
   * which is {@code fdatasync} on Linux: the data and the file size, which is all a reader needs,
   * but not other metadata such as the modification time. Records written before a {@link #roll}
   * were already forced by it.
   *
   * <p>In the deliberately broken buffered mode this does nothing, so writes stay at risk.
   */
  public void sync() throws IOException {
    if (unsafePending != null) {
      return;
    }
    channel.force(false);
  }

  /**
   * Closes the current segment and starts a new one whose first record will be {@code nextSeq}.
   * Does nothing if the current segment has no records yet.
   */
  public void roll(long nextSeq) throws IOException {
    if (!segmentHasRecords) {
      return;
    }
    flushUnsafePending();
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
        flushUnsafePending();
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
        io.open(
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
    io.atomicMove(tmp, target);
    io.fsyncDirectory(dir);
    channel = io.open(target, StandardOpenOption.WRITE);
    segmentStartSeq = startSeq;
    position = channel.size();
    segmentHasRecords = false;
  }

  private void writeFully(ByteBuffer buf, long at) throws IOException {
    while (buf.hasRemaining()) {
      at += channel.write(buf, at);
    }
  }

  private void flushUnsafePending() throws IOException {
    if (unsafePending == null || unsafePending.size() == 0) {
      return;
    }
    byte[] bytes = unsafePending.toByteArray();
    writeFully(ByteBuffer.wrap(bytes), position - bytes.length);
    unsafePending.reset();
  }
}
