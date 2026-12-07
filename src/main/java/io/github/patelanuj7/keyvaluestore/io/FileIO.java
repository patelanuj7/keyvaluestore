package io.github.patelanuj7.keyvaluestore.io;

import java.io.Closeable;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.util.List;

/**
 * Every file-system operation the storage engine performs. The WAL, snapshot, compaction and
 * recovery code go through this interface instead of calling {@code Files} and {@code FileChannel}
 * directly, so that tests can run the real engine on a simulated file system that models exactly
 * which bytes and directory entries survive a power loss.
 *
 * <p>The durability contract is POSIX's, made explicit:
 *
 * <ul>
 *   <li>Bytes written to a file are durable only after {@link FileChannel#force} on it.
 *   <li>Creating, renaming or deleting a file changes its directory; that change is durable only
 *       after {@link #fsyncDirectory} on the parent directory.
 * </ul>
 */
public interface FileIO {

  /** The real file system, via {@code java.nio}. */
  static FileIO real() {
    return RealFileIO.INSTANCE;
  }

  /** Opens a file, as {@link FileChannel#open(Path, OpenOption...)}. */
  FileChannel open(Path file, OpenOption... options) throws IOException;

  /** Lists the entries of {@code dir} (any order). */
  List<Path> list(Path dir) throws IOException;

  /** Size of {@code file} in bytes. */
  long size(Path file) throws IOException;

  /** Whether {@code dir} exists and is a directory. */
  boolean isDirectory(Path dir);

  /** Creates {@code dir} and any missing parents. Does not make them durable by itself. */
  void createDirectories(Path dir) throws IOException;

  /** Deletes {@code file}; the parent directory must be fsynced to make this durable. */
  void delete(Path file) throws IOException;

  /**
   * Atomically renames {@code source} to {@code target}, replacing it; the parent directory must be
   * fsynced to make this durable. See {@link FileSync#atomicMove}.
   */
  void atomicMove(Path source, Path target) throws IOException;

  /** Makes the directory entries of {@code dir} durable. See {@link FileSync#fsyncDirectory}. */
  void fsyncDirectory(Path dir) throws IOException;

  /**
   * Takes an exclusive lock on the data directory {@code dir}, released by closing the result or by
   * the death of the process.
   *
   * @throws io.github.patelanuj7.keyvaluestore.store.StorageException if it is already locked
   */
  Closeable lockDirectory(Path dir);
}
