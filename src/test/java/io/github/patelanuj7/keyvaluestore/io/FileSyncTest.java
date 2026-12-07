package io.github.patelanuj7.keyvaluestore.io;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.patelanuj7.keyvaluestore.testing.TestDir;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class FileSyncTest {

  @TestDir Path dir;

  @Test
  void fsyncDirectorySucceedsOnEveryPlatform() throws Exception {
    // A no-op on Windows; a real directory fsync elsewhere. Either way it must not throw.
    FileSync.fsyncDirectory(dir);
  }

  @Test
  void atomicMoveReplacesExistingTarget() throws Exception {
    Path source = Files.writeString(dir.resolve("a.tmp"), "new");
    Path target = Files.writeString(dir.resolve("a"), "old");
    FileSync.atomicMove(source, target);
    assertThat(source).doesNotExist();
    assertThat(target).hasContent("new");
  }

  @Test
  void truncateShortensFile() throws Exception {
    Path file = Files.write(dir.resolve("f"), new byte[100]);
    FileSync.truncate(file, 40);
    assertThat(Files.size(file)).isEqualTo(40);
  }
}
