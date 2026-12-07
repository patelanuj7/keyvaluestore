package io.github.patelanuj7.keyvaluestore.snapshot;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.github.patelanuj7.keyvaluestore.io.CrashPoints;
import io.github.patelanuj7.keyvaluestore.io.FileIO;
import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.zip.CRC32C;
import java.util.zip.CheckedOutputStream;

/**
 * Writes a point-in-time copy of the store to disk, atomically.
 *
 * <p>File format (big-endian):
 *
 * <pre>
 * header:  magic "SKVSNAP1" (8) | version int32 | lastSeq int64 | entryCount int64
 * entries: keyLen int32 | key (UTF-8) | valLen int32 | value      (entryCount times)
 * footer:  crc32c int32 over every byte before it
 * </pre>
 *
 * <p>Atomicity: the snapshot is written to {@code snapshot-N.tmp}, fsynced, renamed to {@code
 * snapshot-N.snap} with {@code ATOMIC_MOVE}, and then the directory is fsynced. A crash at any
 * point leaves either no {@code .snap} for N or a complete one; recovery deletes stray {@code .tmp}
 * files. The footer CRC is a second line of defence against a torn or damaged file.
 */
public final class SnapshotWriter {

  static final byte[] MAGIC = "SKVSNAP1".getBytes(UTF_8);
  static final int VERSION = 1;
  static final int HEADER_BYTES = 8 + 4 + 8 + 8;
  static final int FOOTER_BYTES = 4;

  private SnapshotWriter() {}

  /**
   * Writes {@code entries} as the snapshot for {@code lastSeq} into {@code dir}. Returns only after
   * the snapshot file and its directory entry are durable. The caller must not modify {@code
   * entries} while this runs.
   */
  public static SnapshotInfo write(
      Path dir, long lastSeq, Map<String, byte[]> entries, CrashPoints crashPoints)
      throws IOException {
    return write(FileIO.real(), dir, lastSeq, entries, crashPoints);
  }

  /** As {@link #write(Path, long, Map, CrashPoints)}, through {@code io}. */
  public static SnapshotInfo write(
      FileIO io, Path dir, long lastSeq, Map<String, byte[]> entries, CrashPoints crashPoints)
      throws IOException {
    Path tmp = dir.resolve(Snapshots.tmpFileName(lastSeq));
    Path target = dir.resolve(Snapshots.fileName(lastSeq));
    long size;
    try (FileChannel channel =
        io.open(
            tmp,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE)) {
      CRC32C crc = new CRC32C();
      // Streams are not closed individually: closing them would close the channel too early.
      DataOutputStream out =
          new DataOutputStream(
              new CheckedOutputStream(
                  new BufferedOutputStream(Channels.newOutputStream(channel), 1 << 16), crc));
      out.write(MAGIC);
      out.writeInt(VERSION);
      out.writeLong(lastSeq);
      out.writeLong(entries.size());
      for (Map.Entry<String, byte[]> e : entries.entrySet()) {
        byte[] key = e.getKey().getBytes(UTF_8);
        byte[] value = e.getValue();
        out.writeInt(key.length);
        out.write(key);
        out.writeInt(value.length);
        out.write(value);
      }
      out.flush();
      ByteBuffer footer = ByteBuffer.allocate(FOOTER_BYTES).putInt((int) crc.getValue()).flip();
      while (footer.hasRemaining()) {
        channel.write(footer);
      }
      crashPoints.hit(CrashPoints.AFTER_SNAPSHOT_TMP_WRITE);
      channel.force(true);
      size = channel.size();
    }
    crashPoints.hit(CrashPoints.BEFORE_RENAME);
    io.atomicMove(tmp, target);
    crashPoints.hit(CrashPoints.AFTER_RENAME_BEFORE_DIR_FSYNC);
    io.fsyncDirectory(dir);
    return new SnapshotInfo(target, lastSeq, entries.size(), size);
  }
}
