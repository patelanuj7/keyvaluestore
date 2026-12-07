package io.github.patelanuj7.keyvaluestore.snapshot;

import io.github.patelanuj7.keyvaluestore.io.FileIO;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.OptionalLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Naming and discovery of snapshot files: {@code snapshot-<lastSeq, 20 digits>.snap}, written via
 * {@code snapshot-<lastSeq>.tmp}. A snapshot that failed verification is renamed to {@code
 * .corrupt} so it is kept for inspection but never loaded again.
 */
public final class Snapshots {

  private static final Pattern SNAP = Pattern.compile("snapshot-(\\d{20})\\.snap");
  private static final Pattern TMP = Pattern.compile("snapshot-(\\d{20})\\.tmp");

  private Snapshots() {}

  /** A snapshot file and the last seq encoded in its name. */
  public record SnapshotFile(Path path, long lastSeq) {}

  public static String fileName(long lastSeq) {
    return "snapshot-%020d.snap".formatted(lastSeq);
  }

  public static String tmpFileName(long lastSeq) {
    return "snapshot-%020d.tmp".formatted(lastSeq);
  }

  public static String corruptFileName(long lastSeq) {
    return "snapshot-%020d.corrupt".formatted(lastSeq);
  }

  public static OptionalLong parseLastSeq(String fileName) {
    Matcher m = SNAP.matcher(fileName);
    return m.matches() ? OptionalLong.of(Long.parseLong(m.group(1))) : OptionalLong.empty();
  }

  /** Lists completed snapshots, newest (highest last seq) first. */
  public static List<SnapshotFile> listNewestFirst(Path dir) throws IOException {
    return listNewestFirst(FileIO.real(), dir);
  }

  /** As {@link #listNewestFirst(Path)}, through {@code io}. */
  public static List<SnapshotFile> listNewestFirst(FileIO io, Path dir) throws IOException {
    List<SnapshotFile> result = new ArrayList<>();
    for (Path p : io.list(dir)) {
      parseLastSeq(p.getFileName().toString())
          .ifPresent(seq -> result.add(new SnapshotFile(p, seq)));
    }
    result.sort(Comparator.comparingLong(SnapshotFile::lastSeq).reversed());
    return result;
  }

  /** Lists {@code .tmp} files left by snapshots that never reached their rename. */
  public static List<Path> listTemporary(Path dir) throws IOException {
    return listTemporary(FileIO.real(), dir);
  }

  /** As {@link #listTemporary(Path)}, through {@code io}. */
  public static List<Path> listTemporary(FileIO io, Path dir) throws IOException {
    return io.list(dir).stream()
        .filter(p -> TMP.matcher(p.getFileName().toString()).matches())
        .toList();
  }
}
