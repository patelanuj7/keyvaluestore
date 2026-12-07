package io.github.patelanuj7.keyvaluestore.store;

import io.github.patelanuj7.keyvaluestore.io.CrashPoints;
import io.github.patelanuj7.keyvaluestore.io.FileIO;
import java.util.Objects;

/**
 * Configuration for a {@link DurableKvStore}. Build one with {@link #builder()}.
 *
 * @param limits key and value size limits
 * @param walSegmentBytes size at which the WAL rolls over to a new segment
 * @param snapshotThresholdBytes WAL bytes written since the last snapshot that trigger a new one in
 *     the background; 0 disables automatic snapshots
 * @param fsyncMode when WAL appends are forced to disk; anything but {@link FsyncMode#ALWAYS}
 *     weakens the durability guarantee
 * @param crashPoints test hook for simulating crashes; {@link CrashPoints#NONE} in production
 * @param fileIO the file system to use; {@link FileIO#real()} in production, a simulated one in
 *     power-loss tests
 * @param unsafeBufferedWal <b>deliberately breaks durability</b> by acknowledging writes that are
 *     still in a user-space buffer; exists only to show that the crash harness detects lost writes
 */
public record StoreOptions(
    KeyValueLimits limits,
    long walSegmentBytes,
    long snapshotThresholdBytes,
    FsyncMode fsyncMode,
    CrashPoints crashPoints,
    FileIO fileIO,
    boolean unsafeBufferedWal) {

  /** Default WAL segment size: 64 MiB. */
  public static final long DEFAULT_WAL_SEGMENT_BYTES = 64L * 1024 * 1024;

  /** Default snapshot trigger: 64 MiB of WAL since the last snapshot. */
  public static final long DEFAULT_SNAPSHOT_THRESHOLD_BYTES = 64L * 1024 * 1024;

  public StoreOptions {
    Objects.requireNonNull(limits, "limits");
    Objects.requireNonNull(fsyncMode, "fsyncMode");
    Objects.requireNonNull(crashPoints, "crashPoints");
    Objects.requireNonNull(fileIO, "fileIO");
    if (walSegmentBytes < 1024) {
      throw new IllegalArgumentException("walSegmentBytes must be >= 1024: " + walSegmentBytes);
    }
    if (snapshotThresholdBytes < 0) {
      throw new IllegalArgumentException(
          "snapshotThresholdBytes must be >= 0: " + snapshotThresholdBytes);
    }
  }

  public static StoreOptions defaults() {
    return builder().build();
  }

  public static Builder builder() {
    return new Builder();
  }

  /** Builder for {@link StoreOptions}. */
  public static final class Builder {
    private KeyValueLimits limits = KeyValueLimits.DEFAULT;
    private long walSegmentBytes = DEFAULT_WAL_SEGMENT_BYTES;
    private long snapshotThresholdBytes = DEFAULT_SNAPSHOT_THRESHOLD_BYTES;
    private FsyncMode fsyncMode = FsyncMode.ALWAYS;
    private CrashPoints crashPoints = CrashPoints.NONE;
    private FileIO fileIO = FileIO.real();
    private boolean unsafeBufferedWal;

    private Builder() {}

    public Builder limits(KeyValueLimits limits) {
      this.limits = limits;
      return this;
    }

    public Builder walSegmentBytes(long walSegmentBytes) {
      this.walSegmentBytes = walSegmentBytes;
      return this;
    }

    /** Sets the automatic snapshot trigger; 0 disables automatic snapshots. */
    public Builder snapshotThresholdBytes(long snapshotThresholdBytes) {
      this.snapshotThresholdBytes = snapshotThresholdBytes;
      return this;
    }

    public Builder fsyncMode(FsyncMode fsyncMode) {
      this.fsyncMode = fsyncMode;
      return this;
    }

    public Builder crashPoints(CrashPoints crashPoints) {
      this.crashPoints = crashPoints;
      return this;
    }

    public Builder fileIO(FileIO fileIO) {
      this.fileIO = fileIO;
      return this;
    }

    /** Deliberately breaks durability; see {@link StoreOptions#unsafeBufferedWal()}. */
    public Builder unsafeBufferedWal(boolean unsafeBufferedWal) {
      this.unsafeBufferedWal = unsafeBufferedWal;
      return this;
    }

    public StoreOptions build() {
      return new StoreOptions(
          limits,
          walSegmentBytes,
          snapshotThresholdBytes,
          fsyncMode,
          crashPoints,
          fileIO,
          unsafeBufferedWal);
    }
  }
}
