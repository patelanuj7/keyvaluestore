package io.github.patelanuj7.keyvaluestore.store;

import java.nio.file.Path;

/**
 * On-disk data is damaged somewhere other than the tail of the newest WAL segment, where a torn
 * write is expected and repaired. The store refuses to start rather than silently skip data.
 */
public final class CorruptLogException extends StorageException {
  private static final long serialVersionUID = 1L;

  public CorruptLogException(String message) {
    super(message);
  }

  public CorruptLogException(Path file, long offset, String reason) {
    super("corrupt data in %s at offset %d: %s".formatted(file, offset, reason));
  }
}
