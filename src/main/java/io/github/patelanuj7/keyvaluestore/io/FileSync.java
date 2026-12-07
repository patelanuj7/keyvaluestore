package io.github.patelanuj7.keyvaluestore.io;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Locale;

/** Helpers that make file-system metadata changes durable, portably. */
public final class FileSync {

  private static final boolean WINDOWS =
      System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");

  private static final int WINDOWS_MOVE_RETRIES = 20;
  private static final long WINDOWS_MOVE_RETRY_MILLIS = 10;

  private FileSync() {}

  /** Returns {@code true} when running on Windows. */
  public static boolean isWindows() {
    return WINDOWS;
  }

  /**
   * Makes the directory entries in {@code dir} durable: files created, renamed or deleted in it.
   *
   * <p>Why this is needed: {@code fsync} on a file makes its <em>contents</em> durable, but the
   * name that points to the file lives in the parent directory, which is a separate inode. After a
   * power loss, a newly created or renamed file can vanish (or a deleted one reappear) even though
   * its data blocks were flushed, unless the directory itself was fsynced. Ext4 in {@code
   * data=ordered} mode often hides this, but POSIX does not promise it.
   *
   * <p>On Windows this is a no-op: Java cannot open a directory as a {@link FileChannel} there (the
   * call throws), and NTFS journals metadata changes itself. The durability tests and the crash
   * harness run in CI on Linux, where this code path is real.
   */
  public static void fsyncDirectory(Path dir) throws IOException {
    if (WINDOWS) {
      return;
    }
    try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
      channel.force(true);
    }
  }

  /**
   * Atomically renames {@code source} to {@code target}, replacing {@code target} if it exists. The
   * caller must close every handle to both files first and fsync the parent directory after.
   *
   * <p>On Windows, a rename can fail with {@link AccessDeniedException} while another process
   * (typically a virus scanner or indexer) briefly holds the target open, so it is retried for up
   * to about 200 ms there. On other systems a failure is reported immediately.
   */
  public static void atomicMove(Path source, Path target) throws IOException {
    for (int attempt = 0; ; attempt++) {
      try {
        Files.move(
            source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        return;
      } catch (AccessDeniedException e) {
        if (!WINDOWS || attempt >= WINDOWS_MOVE_RETRIES) {
          throw e;
        }
        try {
          Thread.sleep(WINDOWS_MOVE_RETRY_MILLIS);
        } catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
          InterruptedIOException iioe = new InterruptedIOException("interrupted during rename");
          iioe.addSuppressed(e);
          throw iioe;
        }
      }
    }
  }

  /** Truncates {@code file} to {@code length} bytes and forces the change to disk. */
  public static void truncate(Path file, long length) throws IOException {
    try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
      channel.truncate(length);
      channel.force(true);
    }
  }
}
