package io.github.patelanuj7.keyvaluestore.wal;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.patelanuj7.keyvaluestore.io.FileSync;
import io.github.patelanuj7.keyvaluestore.store.DurableKvStore;
import io.github.patelanuj7.keyvaluestore.store.KvStoreModel;
import io.github.patelanuj7.keyvaluestore.store.StoreOptions;
import io.github.patelanuj7.keyvaluestore.testing.TestDir;
import io.github.patelanuj7.keyvaluestore.testing.TestDirExtension;
import io.github.patelanuj7.keyvaluestore.testing.TestFiles;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Simulates a crash at every possible point of an append: for every byte offset in the final WAL
 * segment, truncate there, recover, and check that the store holds exactly the records that were
 * completely written before that offset. Nothing more (no half record is applied) and nothing less
 * (no complete record is dropped).
 */
class TruncateAtEveryOffsetTest {

  private static final StoreOptions OPTIONS = StoreOptions.builder().walSegmentBytes(2048).build();

  @TestDir Path original;
  @TestDir Path scratch;

  @Test
  void recoversExactlyTheCompleteRecordsBeforeAnyTruncationPoint() throws Exception {
    List<WalRecord> log = writeWorkload();
    List<WalSegments.SegmentFile> segments = WalSegments.list(original);
    assertThat(segments).as("workload spans several segments").hasSizeGreaterThanOrEqualTo(3);
    WalSegments.SegmentFile last = segments.getLast();
    byte[] lastBytes = Files.readAllBytes(last.path());
    List<Integer> recordEnds = recordEndOffsets(lastBytes);
    assertThat(recordEnds).as("final segment holds several records").hasSizeGreaterThan(5);

    for (int cut = 0; cut <= lastBytes.length; cut++) {
      Path dir = scratch.resolve("cut-" + cut);
      TestFiles.copyDirectory(original, dir);
      FileSync.truncate(dir.resolve(last.path().getFileName()), cut);

      long completeInLast = cut < WalSegmentHeader.BYTES ? 0 : countAtMost(recordEnds, cut);
      long expectedLastSeq = last.startSeq() - 1 + completeInLast;
      long goodEnd =
          cut < WalSegmentHeader.BYTES
              ? 0
              : completeInLast == 0
                  ? WalSegmentHeader.BYTES
                  : recordEnds.get((int) completeInLast - 1);

      try (DurableKvStore store = DurableKvStore.open(dir, OPTIONS)) {
        assertThat(store.lastSeq()).as("lastSeq after cut at %d", cut).isEqualTo(expectedLastSeq);
        KvStoreModel.assertSameContents(store, replay(log, expectedLastSeq));
        assertThat(store.recoveryReport().bytesTruncated())
            .as("bytes truncated at cut %d", cut)
            .isEqualTo(cut - goodEnd);
        // The repaired log must accept new writes that survive another restart.
        store.set("after-crash", ("cut" + cut).getBytes(UTF_8));
      }
      try (DurableKvStore store = DurableKvStore.open(dir, OPTIONS)) {
        assertThat(store.lastSeq()).isEqualTo(expectedLastSeq + 1);
        assertThat(store.get("after-crash").orElseThrow()).isEqualTo(("cut" + cut).getBytes(UTF_8));
        assertThat(store.recoveryReport().bytesTruncated()).isZero();
      }
      TestDirExtension.deleteRecursively(dir);
    }
  }

  /** Writes a mix of sets (including empty and larger values), overwrites and deletes. */
  private List<WalRecord> writeWorkload() {
    List<WalRecord> log = new ArrayList<>();
    try (DurableKvStore store = DurableKvStore.open(original, OPTIONS)) {
      for (int i = 0; i < 120; i++) {
        String key = "key" + (i % 17);
        if (i % 11 == 10 && store.get(key).isPresent()) {
          store.delete(key);
          log.add(WalRecord.delete(store.lastSeq(), key));
        } else {
          byte[] value = new byte[i % 13 == 0 ? 0 : (i * 7) % 90];
          for (int b = 0; b < value.length; b++) {
            value[b] = (byte) (i + b);
          }
          store.set(key, value);
          log.add(WalRecord.set(store.lastSeq(), key, value));
        }
      }
    }
    return log;
  }

  private static List<Integer> recordEndOffsets(byte[] segment) {
    ByteBuffer buf = ByteBuffer.wrap(segment);
    List<Integer> ends = new ArrayList<>();
    int offset = WalSegmentHeader.BYTES;
    while (offset < segment.length) {
      var valid = (WalRecordCodec.Valid) WalRecordCodec.decode(buf, offset);
      offset += valid.size();
      ends.add(offset);
    }
    return ends;
  }

  private static long countAtMost(List<Integer> ends, int cut) {
    return ends.stream().filter(end -> end <= cut).count();
  }

  private static Map<String, byte[]> replay(List<WalRecord> log, long upToSeq) {
    Map<String, byte[]> model = new HashMap<>();
    for (WalRecord r : log) {
      if (r.seq() > upToSeq) {
        break;
      }
      switch (r.type()) {
        case SET -> model.put(r.key(), r.value());
        case DELETE -> model.remove(r.key());
      }
    }
    return model;
  }
}
