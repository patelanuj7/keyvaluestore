package io.github.patelanuj7.keyvaluestore.wal;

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
 * Naming and discovery of WAL segment files: {@code wal-<startSeq, 20 digits>.log}. The zero
 * padding makes lexical and numeric order agree, which helps anyone listing the directory by hand.
 */
public final class WalSegments {

  /** Suffix of a segment that is still being created and must be ignored by recovery. */
  public static final String TMP_SUFFIX = ".tmp";

  private static final Pattern NAME = Pattern.compile("wal-(\\d{20})\\.log");

  private WalSegments() {}

  /** A segment file on disk and the start seq encoded in its name. */
  public record SegmentFile(Path path, long startSeq) {}

  public static String fileName(long startSeq) {
    return "wal-%020d.log".formatted(startSeq);
  }

  /** Parses the start seq from a segment file name, or returns empty if it is not one. */
  public static OptionalLong parseStartSeq(String fileName) {
    Matcher m = NAME.matcher(fileName);
    return m.matches() ? OptionalLong.of(Long.parseLong(m.group(1))) : OptionalLong.empty();
  }

  /** Lists the segment files in {@code dir} in ascending start-seq order. */
  public static List<SegmentFile> list(Path dir) throws IOException {
    return list(FileIO.real(), dir);
  }

  /** As {@link #list(Path)}, through {@code io}. */
  public static List<SegmentFile> list(FileIO io, Path dir) throws IOException {
    List<SegmentFile> segments = new ArrayList<>();
    for (Path p : io.list(dir)) {
      parseStartSeq(p.getFileName().toString())
          .ifPresent(seq -> segments.add(new SegmentFile(p, seq)));
    }
    segments.sort(Comparator.comparingLong(SegmentFile::startSeq));
    return segments;
  }

  /** Lists leftover {@code wal-*.log.tmp} files from segment creations that never finished. */
  public static List<Path> listTemporary(Path dir) throws IOException {
    return listTemporary(FileIO.real(), dir);
  }

  /** As {@link #listTemporary(Path)}, through {@code io}. */
  public static List<Path> listTemporary(FileIO io, Path dir) throws IOException {
    return io.list(dir).stream()
        .filter(
            p -> {
              String name = p.getFileName().toString();
              return name.endsWith(TMP_SUFFIX)
                  && parseStartSeq(name.substring(0, name.length() - TMP_SUFFIX.length()))
                      .isPresent();
            })
        .toList();
  }
}
