package io.github.patelanuj7.keyvaluestore.store;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.patelanuj7.keyvaluestore.testing.TestDir;
import io.github.patelanuj7.keyvaluestore.wal.WalSegments;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class DurableKvStoreTest {

  @TestDir Path dir;

  private DurableKvStore open() {
    return DurableKvStore.open(dir, StoreOptions.defaults());
  }

  @Test
  void writesSurviveReopen() {
    try (DurableKvStore store = open()) {
      for (int i = 0; i < 1_000; i++) {
        store.set("key" + i, ("value" + i).getBytes(UTF_8));
      }
      store.delete("key7");
      store.set("key8", "overwritten".getBytes(UTF_8));
    }
    try (DurableKvStore store = open()) {
      assertThat(store.size()).isEqualTo(999);
      assertThat(store.get("key7")).isEmpty();
      assertThat(store.get("key8").orElseThrow()).isEqualTo("overwritten".getBytes(UTF_8));
      assertThat(store.get("key999").orElseThrow()).isEqualTo("value999".getBytes(UTF_8));
      assertThat(store.lastSeq()).isEqualTo(1_002);
      assertThat(store.recoveryReport().recordsReplayed()).isEqualTo(1_002);
      assertThat(store.recoveryReport().bytesTruncated()).isZero();
    }
  }

  @Test
  void writesAfterReopenContinueTheSequence() {
    try (DurableKvStore store = open()) {
      store.set("a", new byte[] {1});
    }
    try (DurableKvStore store = open()) {
      store.set("b", new byte[] {2});
      assertThat(store.lastSeq()).isEqualTo(2);
    }
    try (DurableKvStore store = open()) {
      assertThat(store.get("a")).isPresent();
      assertThat(store.get("b")).isPresent();
    }
  }

  @Test
  void deletingAMissingKeyWritesNothing() {
    try (DurableKvStore store = open()) {
      long before = store.walBytes();
      assertThat(store.delete("nope")).isFalse();
      assertThat(store.lastSeq()).isZero();
      assertThat(store.walBytes()).isEqualTo(before);
    }
  }

  @Test
  void emptyValuesSurviveReopen() {
    try (DurableKvStore store = open()) {
      store.set("empty", new byte[0]);
    }
    try (DurableKvStore store = open()) {
      assertThat(store.get("empty")).hasValueSatisfying(v -> assertThat(v).isEmpty());
    }
  }

  @Test
  void rollsOverSegmentsAndReplaysThemAll() throws Exception {
    StoreOptions small = StoreOptions.builder().walSegmentBytes(1024).build();
    try (DurableKvStore store = DurableKvStore.open(dir, small)) {
      for (int i = 0; i < 500; i++) {
        store.set("k" + (i % 50), ("v" + i).getBytes(UTF_8));
      }
    }
    assertThat(WalSegments.list(dir)).hasSizeGreaterThan(5);
    try (DurableKvStore store = DurableKvStore.open(dir, small)) {
      assertThat(store.size()).isEqualTo(50);
      for (int k = 0; k < 50; k++) {
        assertThat(store.get("k" + k).orElseThrow()).isEqualTo(("v" + (450 + k)).getBytes(UTF_8));
      }
    }
  }

  @Test
  void aDirectoryCanOnlyBeOpenedOnce() {
    try (DurableKvStore store = open()) {
      assertThat(store.directory()).isEqualTo(dir.toAbsolutePath());
      assertThatThrownBy(this::open).isInstanceOf(StorageException.class);
    }
    open().close();
  }

  @Test
  void createsMissingDataDirectory() {
    Path nested = dir.resolve("a").resolve("b");
    try (DurableKvStore store = DurableKvStore.open(nested, StoreOptions.defaults())) {
      store.set("k", new byte[] {1});
    }
    assertThat(nested).isDirectory();
  }

  @Test
  void validatesBeforeWriting() {
    StoreOptions tiny = StoreOptions.builder().limits(new KeyValueLimits(4)).build();
    try (DurableKvStore store = DurableKvStore.open(dir, tiny)) {
      assertThatThrownBy(() -> store.set("k", new byte[5]))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> store.set("bad key", new byte[1]))
          .isInstanceOf(IllegalArgumentException.class);
      assertThat(store.lastSeq()).isZero();
    }
  }

  @Test
  void fsyncNeverStillPersistsAcrossACleanClose() {
    StoreOptions never = StoreOptions.builder().fsyncMode(FsyncMode.NEVER).build();
    try (DurableKvStore store = DurableKvStore.open(dir, never)) {
      store.set("k", "v".getBytes(UTF_8));
    }
    try (DurableKvStore store = open()) {
      assertThat(store.get("k").orElseThrow()).isEqualTo("v".getBytes(UTF_8));
    }
  }

  @Test
  void unsafeBufferedWalLosesAcknowledgedWritesOnACrash() throws Exception {
    // A "crash" here: copy the files while the store is still open, then recover from the copy.
    // The deliberately broken mode must lose writes that were acknowledged; the safe one must not.
    for (boolean unsafe : new boolean[] {false, true}) {
      Path live = dir.resolve(unsafe ? "unsafe" : "safe");
      Path crashed = dir.resolve(unsafe ? "unsafe-crashed" : "safe-crashed");
      StoreOptions options = StoreOptions.builder().unsafeBufferedWal(unsafe).build();
      try (DurableKvStore store = DurableKvStore.open(live, options)) {
        for (int i = 0; i < 10; i++) {
          store.set("k" + i, "v".getBytes(UTF_8));
        }
        io.github.patelanuj7.keyvaluestore.testing.TestFiles.copyDirectory(live, crashed);
      }
      java.nio.file.Files.deleteIfExists(crashed.resolve("LOCK"));
      try (DurableKvStore recovered = DurableKvStore.open(crashed, StoreOptions.defaults())) {
        assertThat(recovered.size()).as("unsafe=%s", unsafe).isEqualTo(unsafe ? 0 : 10);
      }
    }
  }

  @Test
  void parsesFsyncModes() {
    assertThat(FsyncMode.parse("always")).isEqualTo(FsyncMode.ALWAYS);
    assertThat(FsyncMode.parse("NEVER")).isEqualTo(FsyncMode.NEVER);
    assertThatThrownBy(() -> FsyncMode.parse("sometimes"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void operationsAfterCloseFail() {
    DurableKvStore store = open();
    store.close();
    store.close();
    assertThatThrownBy(() -> store.get("k")).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> store.set("k", new byte[0])).isInstanceOf(IllegalStateException.class);
  }
}
