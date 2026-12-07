package io.github.patelanuj7.keyvaluestore.snapshot;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.patelanuj7.keyvaluestore.io.CrashPoints;
import io.github.patelanuj7.keyvaluestore.io.FileSync;
import io.github.patelanuj7.keyvaluestore.store.CorruptLogException;
import io.github.patelanuj7.keyvaluestore.testing.TestDir;
import io.github.patelanuj7.keyvaluestore.testing.TestFiles;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SnapshotFileTest {

  @TestDir Path dir;

  @Test
  void roundTripsEntries() throws Exception {
    Map<String, byte[]> entries = sampleEntries();
    SnapshotInfo info = SnapshotWriter.write(dir, 42, entries, CrashPoints.NONE);

    assertThat(info.path()).hasFileName(Snapshots.fileName(42));
    assertThat(info.entries()).isEqualTo(entries.size());
    assertThat(info.bytes()).isEqualTo(Files.size(info.path()));
    assertThat(Snapshots.listTemporary(dir)).isEmpty();

    Map<String, byte[]> loaded = new HashMap<>();
    assertThat(SnapshotReader.readInto(info.path(), loaded)).isEqualTo(42);
    assertThat(loaded).containsOnlyKeys(entries.keySet());
    entries.forEach((k, v) -> assertThat(loaded.get(k)).isEqualTo(v));
  }

  @Test
  void roundTripsAnEmptySnapshot() throws Exception {
    SnapshotInfo info = SnapshotWriter.write(dir, 0, Map.of(), CrashPoints.NONE);
    Map<String, byte[]> loaded = new HashMap<>();
    assertThat(SnapshotReader.readInto(info.path(), loaded)).isZero();
    assertThat(loaded).isEmpty();
  }

  @Test
  void listsNewestFirst() throws Exception {
    SnapshotWriter.write(dir, 5, Map.of(), CrashPoints.NONE);
    SnapshotWriter.write(dir, 50, Map.of(), CrashPoints.NONE);
    SnapshotWriter.write(dir, 7, Map.of(), CrashPoints.NONE);
    assertThat(Snapshots.listNewestFirst(dir))
        .extracting(Snapshots.SnapshotFile::lastSeq)
        .containsExactly(50L, 7L, 5L);
  }

  @Test
  void everySingleBitFlipIsDetected() throws Exception {
    SnapshotInfo info = SnapshotWriter.write(dir, 9, sampleEntries(), CrashPoints.NONE);
    byte[] pristine = Files.readAllBytes(info.path());
    for (int offset = 0; offset < pristine.length; offset++) {
      for (int bit = 0; bit < 8; bit++) {
        Files.write(info.path(), pristine);
        TestFiles.flipBit(info.path(), offset, bit);
        int at = offset;
        int b = bit;
        assertThatThrownBy(() -> SnapshotReader.readInto(info.path(), new HashMap<>()))
            .as("offset %d bit %d", at, b)
            .isInstanceOf(CorruptLogException.class);
      }
    }
  }

  @Test
  void everyTruncationIsDetected() throws Exception {
    SnapshotInfo info = SnapshotWriter.write(dir, 9, sampleEntries(), CrashPoints.NONE);
    byte[] pristine = Files.readAllBytes(info.path());
    for (int cut = 0; cut < pristine.length; cut++) {
      Files.write(info.path(), pristine);
      FileSync.truncate(info.path(), cut);
      int at = cut;
      assertThatThrownBy(() -> SnapshotReader.readInto(info.path(), new HashMap<>()))
          .as("cut at %d", at)
          .isInstanceOf(CorruptLogException.class);
    }
  }

  @Test
  void crashBeforeRenameLeavesOnlyATemporaryFile() throws Exception {
    CrashPoints crash =
        name -> {
          if (name.equals(CrashPoints.BEFORE_RENAME)) {
            throw new IOException("simulated crash");
          }
        };
    assertThatThrownBy(() -> SnapshotWriter.write(dir, 3, sampleEntries(), crash))
        .hasMessage("simulated crash");
    assertThat(Snapshots.listNewestFirst(dir)).isEmpty();
    assertThat(Snapshots.listTemporary(dir)).hasSize(1);
  }

  private static Map<String, byte[]> sampleEntries() {
    Map<String, byte[]> entries = new HashMap<>();
    entries.put("a", "alpha".getBytes(UTF_8));
    entries.put("empty", new byte[0]);
    entries.put("ключ", "значение".getBytes(UTF_8));
    entries.put("k".repeat(256), new byte[300]);
    return entries;
  }
}
