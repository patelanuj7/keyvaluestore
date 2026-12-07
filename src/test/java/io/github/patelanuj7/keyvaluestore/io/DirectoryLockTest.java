package io.github.patelanuj7.keyvaluestore.io;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.patelanuj7.keyvaluestore.store.StorageException;
import io.github.patelanuj7.keyvaluestore.testing.TestDir;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class DirectoryLockTest {

  @TestDir Path dir;

  @Test
  void secondAcquireFailsUntilFirstIsReleased() throws Exception {
    DirectoryLock first = DirectoryLock.acquire(dir);
    assertThatThrownBy(() -> DirectoryLock.acquire(dir))
        .isInstanceOf(StorageException.class)
        .hasMessageContaining("already open");
    first.close();
    DirectoryLock.acquire(dir).close();
  }
}
