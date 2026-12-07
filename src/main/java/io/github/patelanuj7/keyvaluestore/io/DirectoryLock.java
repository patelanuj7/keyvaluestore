package io.github.patelanuj7.keyvaluestore.io;

import io.github.patelanuj7.keyvaluestore.store.StorageException;
import java.io.Closeable;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * An exclusive lock on a data directory, so that two processes (or two stores in one process) never
 * append to the same WAL. The operating system releases the lock when the process dies, including
 * on {@code kill -9}.
 */
public final class DirectoryLock implements Closeable {

  /** Name of the lock file inside the data directory. */
  public static final String FILE_NAME = "LOCK";

  private final FileChannel channel;
  private final FileLock lock;

  private DirectoryLock(FileChannel channel, FileLock lock) {
    this.channel = channel;
    this.lock = lock;
  }

  /**
   * Acquires the lock for {@code dir}.
   *
   * @throws StorageException if the directory is already locked or the lock file cannot be opened
   */
  public static DirectoryLock acquire(Path dir) {
    Path file = dir.resolve(FILE_NAME);
    FileChannel channel;
    try {
      channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
    } catch (IOException e) {
      throw new StorageException("cannot open lock file " + file, e);
    }
    try {
      FileLock lock = channel.tryLock();
      if (lock == null) {
        throw new StorageException("data directory is in use by another process: " + dir);
      }
      return new DirectoryLock(channel, lock);
    } catch (OverlappingFileLockException e) {
      closeQuietly(channel);
      throw new StorageException("data directory is already open in this process: " + dir, e);
    } catch (IOException e) {
      closeQuietly(channel);
      throw new StorageException("cannot lock " + file, e);
    } catch (StorageException e) {
      closeQuietly(channel);
      throw e;
    }
  }

  @Override
  public void close() throws IOException {
    try {
      lock.release();
    } finally {
      channel.close();
    }
  }

  private static void closeQuietly(FileChannel channel) {
    try {
      channel.close();
    } catch (IOException ignored) {
      // Already failing; the original exception is more useful.
    }
  }
}
