package io.github.patelanuj7.keyvaluestore.store;

/**
 * An I/O failure in the storage layer. Checked {@link java.io.IOException}s are wrapped in this
 * unchecked type at the boundary of the storage modules, so callers deal with one small set of
 * domain exceptions.
 */
public class StorageException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  public StorageException(String message) {
    super(message);
  }

  public StorageException(String message, Throwable cause) {
    super(message, cause);
  }
}
