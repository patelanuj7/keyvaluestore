package io.github.patelanuj7.keyvaluestore.snapshot;

import java.nio.file.Path;

/**
 * A snapshot that has been written and made durable.
 *
 * @param path the {@code .snap} file
 * @param lastSeq every WAL record up to and including this seq is reflected in the snapshot
 * @param entries number of key-value pairs
 * @param bytes file size
 */
public record SnapshotInfo(Path path, long lastSeq, long entries, long bytes) {}
