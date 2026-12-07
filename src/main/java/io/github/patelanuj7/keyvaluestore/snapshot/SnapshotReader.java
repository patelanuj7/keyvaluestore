package io.github.patelanuj7.keyvaluestore.snapshot;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.github.patelanuj7.keyvaluestore.io.FileIO;
import io.github.patelanuj7.keyvaluestore.store.CorruptLogException;
import io.github.patelanuj7.keyvaluestore.store.KeyValueLimits;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Map;
import java.util.zip.CRC32C;
import java.util.zip.CheckedInputStream;

/** Reads and verifies a snapshot written by {@link SnapshotWriter}. */
public final class SnapshotReader {

  private SnapshotReader() {}

  /**
   * Loads the snapshot in {@code file} into {@code target} in a single pass and verifies its
   * checksum at the end.
   *
   * <p>If this throws, {@code target} may hold some of the snapshot's entries and the caller must
   * discard it.
   *
   * @return the snapshot's last seq
   * @throws CorruptLogException if the file is truncated, malformed, or fails its checksum
   */
  public static long readInto(Path file, Map<String, byte[]> target) throws IOException {
    return readInto(FileIO.real(), file, target);
  }

  /** As {@link #readInto(Path, Map)}, through {@code io}. */
  public static long readInto(FileIO io, Path file, Map<String, byte[]> target) throws IOException {
    long size = io.size(file);
    long expectedSeq =
        Snapshots.parseLastSeq(file.getFileName().toString())
            .orElseThrow(() -> new CorruptLogException(file, 0, "not a snapshot file name"));
    if (size < SnapshotWriter.HEADER_BYTES + SnapshotWriter.FOOTER_BYTES) {
      throw new CorruptLogException(file, 0, "snapshot shorter than header and footer");
    }
    long bodyBytes = size - SnapshotWriter.FOOTER_BYTES;
    CRC32C crc = new CRC32C();
    try (InputStream raw =
        new BufferedInputStream(
            Channels.newInputStream(io.open(file, StandardOpenOption.READ)), 1 << 16)) {
      DataInputStream in = new DataInputStream(new CheckedInputStream(raw, crc));
      byte[] magic = new byte[SnapshotWriter.MAGIC.length];
      in.readFully(magic);
      if (!Arrays.equals(magic, SnapshotWriter.MAGIC)) {
        throw new CorruptLogException(file, 0, "bad snapshot magic");
      }
      int version = in.readInt();
      if (version != SnapshotWriter.VERSION) {
        throw new CorruptLogException(file, 8, "unsupported snapshot version " + version);
      }
      long lastSeq = in.readLong();
      long count = in.readLong();
      long offset = SnapshotWriter.HEADER_BYTES;
      for (long i = 0; i < count; i++) {
        int keyLen = in.readInt();
        if (keyLen < 1 || keyLen > KeyValueLimits.MAX_KEY_BYTES || offset + keyLen > bodyBytes) {
          throw new CorruptLogException(file, offset, "bad key length " + keyLen);
        }
        byte[] key = new byte[keyLen];
        in.readFully(key);
        int valLen = in.readInt();
        if (valLen < 0
            || valLen > KeyValueLimits.HARD_MAX_VALUE_BYTES
            || offset + 8 + keyLen + valLen > bodyBytes) {
          throw new CorruptLogException(file, offset, "bad value length " + valLen);
        }
        byte[] value = new byte[valLen];
        in.readFully(value);
        target.put(new String(key, UTF_8), value);
        offset += 8L + keyLen + valLen;
      }
      if (offset != bodyBytes) {
        throw new CorruptLogException(
            file, offset, "%d unexpected bytes before footer".formatted(bodyBytes - offset));
      }
      int computed = (int) crc.getValue();
      int stored = new DataInputStream(raw).readInt(); // read past the checksummed stream
      if (computed != stored) {
        throw new CorruptLogException(file, offset, "snapshot checksum mismatch");
      }
      if (lastSeq != expectedSeq) {
        throw new CorruptLogException(
            file, 12, "header lastSeq %d does not match file name".formatted(lastSeq));
      }
      return lastSeq;
    } catch (EOFException e) {
      throw new CorruptLogException(file, size, "snapshot ends early");
    }
  }
}
