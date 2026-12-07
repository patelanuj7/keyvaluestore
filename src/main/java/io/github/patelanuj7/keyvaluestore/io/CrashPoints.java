package io.github.patelanuj7.keyvaluestore.io;

import java.io.IOException;

/**
 * Named points in multi-step file operations where tests can simulate a process crash.
 *
 * <p>Production code calls {@link #hit(String)} at each point; the default {@link #NONE} does
 * nothing. A test installs an implementation that throws at one chosen point, abandons the store,
 * and checks that reopening the directory recovers every acknowledged write. Because the throw
 * happens after earlier steps have reached the operating system, the files on disk look exactly as
 * they would after {@code kill -9} at that point.
 */
@FunctionalInterface
public interface CrashPoints {

  /** After the WAL rolled to a new segment for a snapshot, before the map is copied. */
  String SNAPSHOT_AFTER_WAL_ROLL = "snapshot_after_wal_roll";

  /** The snapshot's {@code .tmp} file is fully written but not yet fsynced. */
  String AFTER_SNAPSHOT_TMP_WRITE = "after_snapshot_tmp_write";

  /** The {@code .tmp} file is fsynced; the rename to {@code .snap} has not happened. */
  String BEFORE_RENAME = "before_rename";

  /** The snapshot was renamed into place but the directory was not yet fsynced. */
  String AFTER_RENAME_BEFORE_DIR_FSYNC = "after_rename_before_dir_fsync";

  /** Some, but not all, old snapshots have been deleted. */
  String DURING_SNAPSHOT_DELETE = "during_snapshot_delete";

  /** At least one, but not necessarily every, compactable WAL segment has been deleted. */
  String DURING_SEGMENT_DELETE = "during_segment_delete";

  /** All compaction deletes are done; the directory was not yet fsynced. */
  String AFTER_SEGMENT_DELETE = "after_segment_delete";

  /** A new WAL segment's {@code .tmp} file is written but not yet renamed into place. */
  String WAL_SEGMENT_BEFORE_RENAME = "wal_segment_before_rename";

  /** Every point above, for tests that iterate over all of them. */
  java.util.List<String> ALL =
      java.util.List.of(
          SNAPSHOT_AFTER_WAL_ROLL,
          AFTER_SNAPSHOT_TMP_WRITE,
          BEFORE_RENAME,
          AFTER_RENAME_BEFORE_DIR_FSYNC,
          DURING_SNAPSHOT_DELETE,
          DURING_SEGMENT_DELETE,
          AFTER_SEGMENT_DELETE,
          WAL_SEGMENT_BEFORE_RENAME);

  /** Does nothing. Used in production. */
  CrashPoints NONE = name -> {};

  /** Called when execution reaches the named point. */
  void hit(String name) throws IOException;
}
