package io.github.patelanuj7.keyvaluestore.wal;

import io.github.patelanuj7.keyvaluestore.io.FileIO;
import io.github.patelanuj7.keyvaluestore.store.CorruptLogException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.function.Consumer;

/**
 * Reads one WAL segment and classifies how it ends.
 *
 * <p>A segment either ends cleanly after its last record, or with a bad record: one that is
 * incomplete or fails its checksum. A bad record is a <em>torn tail</em> only if no valid record
 * follows it anywhere in the file; that is what an interrupted append looks like. If a valid record
 * with a higher seq appears after the bad one, the damage is in the middle of the log, and reading
 * past it would silently drop acknowledged writes, so this throws {@link CorruptLogException}.
 *
 * <p>Whether a torn tail is acceptable depends on where the segment is in the log, which the caller
 * decides: it is expected in the newest segment and corruption anywhere else.
 */
public final class WalSegmentReader {

  private WalSegmentReader() {}

  /**
   * The result of scanning a segment.
   *
   * @param startSeq seq from the segment header
   * @param lastSeq seq of the last valid record, or {@code startSeq - 1} if there are none
   * @param records number of valid records
   * @param validLength offset just past the last valid record (where a torn tail begins)
   * @param fileLength size of the file
   * @param tornReason why the tail is bad, or {@code null} if the segment ends cleanly
   */
  public record Scan(
      long startSeq,
      long lastSeq,
      long records,
      long validLength,
      long fileLength,
      String tornReason) {

    public boolean torn() {
      return tornReason != null;
    }
  }

  /**
   * Reads every valid record in {@code file} in order and passes it to {@code sink}.
   *
   * @throws CorruptLogException if the header is invalid, seqs are not consecutive, or a bad record
   *     is followed by a valid one
   */
  public static Scan scan(Path file, Consumer<WalRecord> sink) throws IOException {
    return scan(FileIO.real(), file, sink);
  }

  /** As {@link #scan(Path, Consumer)}, through {@code io}. */
  public static Scan scan(FileIO io, Path file, Consumer<WalRecord> sink) throws IOException {
    ByteBuffer buf = readFully(io, file);
    WalSegmentHeader header =
        WalSegmentHeader.decode(buf)
            .orElseThrow(() -> new CorruptLogException(file, 0, "invalid segment header"));
    long nameSeq =
        WalSegments.parseStartSeq(file.getFileName().toString())
            .orElseThrow(() -> new CorruptLogException(file, 0, "not a segment file name"));
    if (header.startSeq() != nameSeq) {
      throw new CorruptLogException(
          file, 0, "header start seq %d does not match file name".formatted(header.startSeq()));
    }

    int offset = WalSegmentHeader.BYTES;
    long lastSeq = header.startSeq() - 1;
    long records = 0;
    while (offset < buf.limit()) {
      WalRecordCodec.Result result = WalRecordCodec.decode(buf, offset);
      if (!(result instanceof WalRecordCodec.Valid valid)) {
        String reason =
            switch (result) {
              case WalRecordCodec.Incomplete r -> r.reason();
              case WalRecordCodec.Invalid r -> r.reason();
              case WalRecordCodec.Valid v -> throw new AssertionError();
            };
        int later = findValidRecordAfter(buf, offset + 1, lastSeq);
        if (later >= 0) {
          throw new CorruptLogException(
              file,
              offset,
              "bad record (%s) followed by a valid record at offset %d".formatted(reason, later));
        }
        return new Scan(header.startSeq(), lastSeq, records, offset, buf.limit(), reason);
      }
      long seq = valid.record().seq();
      if (seq != lastSeq + 1) {
        throw new CorruptLogException(
            file, offset, "expected seq %d but found %d".formatted(lastSeq + 1, seq));
      }
      sink.accept(valid.record());
      lastSeq = seq;
      records++;
      offset += valid.size();
    }
    return new Scan(header.startSeq(), lastSeq, records, offset, buf.limit(), null);
  }

  /**
   * Looks for any valid record with a seq above {@code afterSeq} starting at or after {@code from}.
   * Every byte offset is tried, because a damaged length field means record boundaries after the
   * damage are unknown. Most offsets are rejected by the length plausibility check before any
   * checksum is computed.
   */
  private static int findValidRecordAfter(ByteBuffer buf, int from, long afterSeq) {
    int last = buf.limit() - WalRecordCodec.PREFIX_BYTES - WalRecordCodec.FIXED_BODY_BYTES;
    for (int offset = from; offset <= last; offset++) {
      if (WalRecordCodec.decode(buf, offset) instanceof WalRecordCodec.Valid v
          && v.record().seq() > afterSeq) {
        return offset;
      }
    }
    return -1;
  }

  private static ByteBuffer readFully(FileIO io, Path file) throws IOException {
    try (FileChannel channel = io.open(file, StandardOpenOption.READ)) {
      long size = channel.size();
      if (size > Integer.MAX_VALUE - 8) {
        throw new CorruptLogException(file, 0, "segment too large: " + size + " bytes");
      }
      ByteBuffer buf = ByteBuffer.allocate((int) size);
      while (buf.hasRemaining()) {
        if (channel.read(buf) < 0) {
          break;
        }
      }
      return buf.flip();
    }
  }
}
