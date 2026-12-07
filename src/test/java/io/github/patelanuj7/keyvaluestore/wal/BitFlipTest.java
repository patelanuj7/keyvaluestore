package io.github.patelanuj7.keyvaluestore.wal;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.patelanuj7.keyvaluestore.recovery.RecoveryManager;
import io.github.patelanuj7.keyvaluestore.store.CorruptLogException;
import io.github.patelanuj7.keyvaluestore.testing.TestDir;
import io.github.patelanuj7.keyvaluestore.testing.TestFiles;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Flips every bit of a WAL segment, one at a time. Damage to the newest record is indistinguishable
 * from a torn append and must be truncated (never applied with a wrong value). Damage anywhere
 * before it, header included, hits a record that was durable and acknowledged, and must stop
 * recovery with {@link CorruptLogException}.
 */
class BitFlipTest {

  private static final int RECORDS = 8;

  @TestDir Path dir;
  private Path segment;
  private byte[] pristine;
  private int tailStart;
  private final List<WalRecord> written = new ArrayList<>();

  @BeforeEach
  void writeSegment() throws Exception {
    try (WalWriter writer = WalWriter.open(dir, 1 << 20, null, 1, 0)) {
      for (int seq = 1; seq <= RECORDS; seq++) {
        WalRecord r =
            seq == 4
                ? WalRecord.delete(seq, "k2")
                : WalRecord.set(seq, "k" + seq, ("value-" + seq).getBytes(UTF_8));
        writer.append(r);
        written.add(r);
      }
    }
    segment = WalSegments.list(dir).get(0).path();
    pristine = Files.readAllBytes(segment);
    tailStart = pristine.length - WalRecordCodec.encodedSize(written.getLast());
  }

  private Map<String, byte[]> stateAfter(int records) {
    Map<String, byte[]> state = new HashMap<>();
    for (WalRecord r : written.subList(0, records)) {
      switch (r.type()) {
        case SET -> state.put(r.key(), r.value());
        case DELETE -> state.remove(r.key());
      }
    }
    return state;
  }

  @Test
  void anyFlipInTheTailRecordIsTruncatedNotApplied() throws Exception {
    for (int offset = tailStart; offset < pristine.length; offset++) {
      for (int bit = 0; bit < 8; bit++) {
        Files.write(segment, pristine);
        TestFiles.flipBit(segment, offset, bit);

        Map<String, byte[]> recovered = new HashMap<>();
        RecoveryManager.Result result = RecoveryManager.recover(dir, recovered);

        assertThat(recovered)
            .as("offset %d bit %d", offset, bit)
            .containsOnlyKeys(stateAfter(RECORDS - 1).keySet());
        stateAfter(RECORDS - 1).forEach((k, v) -> assertThat(recovered.get(k)).isEqualTo(v));
        assertThat(result.lastSeq()).isEqualTo(RECORDS - 1);
        assertThat(Files.size(segment)).isEqualTo(tailStart);
      }
    }
  }

  @Test
  void anyFlipBeforeTheTailRecordIsCorruption() throws Exception {
    for (int offset = 0; offset < tailStart; offset++) {
      for (int bit = 0; bit < 8; bit++) {
        Files.write(segment, pristine);
        TestFiles.flipBit(segment, offset, bit);

        int at = offset;
        int b = bit;
        assertThatThrownBy(() -> RecoveryManager.recover(dir, new HashMap<>()))
            .as("offset %d bit %d", at, b)
            .isInstanceOf(CorruptLogException.class);
        assertThat(Files.readAllBytes(segment))
            .as("a corrupt log is never modified")
            .hasSize(pristine.length);
      }
    }
  }
}
