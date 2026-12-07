package io.github.patelanuj7.keyvaluestore.testing;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

/** File helpers for crash-simulation tests. */
public final class TestFiles {
  private TestFiles() {}

  /** Copies every regular file directly inside {@code from} into {@code to}, creating it. */
  public static void copyDirectory(Path from, Path to) throws IOException {
    Files.createDirectories(to);
    try (Stream<Path> files = Files.list(from)) {
      for (Path f : files.filter(Files::isRegularFile).toList()) {
        Files.copy(f, to.resolve(f.getFileName()));
      }
    }
  }

  /** Flips bit {@code bit} of the byte at {@code offset} in {@code file}. */
  public static void flipBit(Path file, int offset, int bit) throws IOException {
    byte[] bytes = Files.readAllBytes(file);
    bytes[offset] ^= (byte) (1 << bit);
    Files.write(file, bytes);
  }
}
