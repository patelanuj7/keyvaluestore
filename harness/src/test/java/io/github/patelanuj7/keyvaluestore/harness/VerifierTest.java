package io.github.patelanuj7.keyvaluestore.harness;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The checker itself must be right, or a clean harness run proves nothing. */
class VerifierTest {

  private static final String K = "key-0001";
  private History history;

  @BeforeEach
  void emptyBaseline() {
    history = new History();
    history.resetBaseline(Map.of(K, Optional.empty()));
  }

  private History.Op set(String id, long sent, long replied) {
    History.Op op = history.begin(id, K, History.Kind.SET, sent);
    if (replied >= 0) {
      op.respondedAt = replied;
      op.status = History.Status.ACKED;
    }
    return op;
  }

  private History.Op delete(String id, long sent, long replied, boolean found) {
    History.Op op = history.begin(id, K, History.Kind.DELETE, sent);
    if (replied >= 0) {
      op.respondedAt = replied;
      op.status = found ? History.Status.ACKED : History.Status.NO_OP;
    }
    return op;
  }

  private List<Verifier.Violation> recover(String opIdOrNull) {
    Optional<String> value =
        opIdOrNull == null ? Optional.empty() : Optional.of(ValueCodec.encode(K, opIdOrNull));
    return Verifier.check(history, Map.of(K, value));
  }

  @Test
  void lastAcknowledgedWriteIsCorrect() {
    set("a", 10, 20);
    set("b", 30, 40);
    assertThat(recover("b")).isEmpty();
  }

  @Test
  void olderAcknowledgedWriteIsALostWrite() {
    set("a", 10, 20);
    set("b", 30, 40);
    assertThat(recover("a"))
        .singleElement()
        .satisfies(v -> assertThat(v.explanation()).startsWith("lost write"));
  }

  @Test
  void inFlightWriteMayOrMayNotSurvive() {
    set("a", 10, 20);
    set("b", 30, -1); // no reply before the kill
    assertThat(recover("a")).isEmpty();
    assertThat(recover("b")).isEmpty();
  }

  @Test
  void concurrentOverlappingWritesMayLandInEitherOrder() {
    set("a", 10, 50);
    set("b", 20, 40); // overlaps a: either could be last
    assertThat(recover("a")).isEmpty();
    assertThat(recover("b")).isEmpty();
  }

  @Test
  void absenceNeedsADeleteThatIsNotSuperseded() {
    set("a", 10, 20);
    delete("d", 30, 40, true);
    assertThat(recover(null)).isEmpty();
    set("b", 50, 60);
    assertThat(recover(null)).isNotEmpty();
  }

  @Test
  void aDeleteThatFoundNothingCannotExplainAbsence() {
    set("a", 10, 20);
    delete("d", 30, 40, false);
    assertThat(recover(null)).isNotEmpty();
  }

  @Test
  void anEmptyBaselineExplainsAbsenceUntilSomethingIsAcknowledged() {
    set("a", 10, -1);
    assertThat(recover(null)).isEmpty();
    set("b", 20, 30);
    assertThat(recover(null)).isNotEmpty();
  }

  @Test
  void aWriteObservedByAReadMustSurvive() {
    set("a", 10, 20);
    History.Op b = set("b", 30, -1); // in flight, but a client read its value
    b.observedByRead = true;
    assertThat(recover("b")).isEmpty();
    assertThat(recover("a")).isNotEmpty();
  }

  @Test
  void unknownOrForeignValuesAreViolations() {
    set("a", 10, 20);
    assertThat(recover("never-written")).isNotEmpty();
    assertThat(Verifier.check(history, Map.of(K, Optional.of(ValueCodec.encode("key-0002", "a")))))
        .singleElement()
        .satisfies(v -> assertThat(v.explanation()).contains("malformed"));
  }

  @Test
  void baselineValueIsCorrectOnlyIfNothingNewerWasAcknowledged() {
    history.resetBaseline(Map.of(K, Optional.of(ValueCodec.encode(K, "old"))));
    assertThat(recover("old")).isEmpty();
    set("new", 10, -1);
    assertThat(recover("old")).isEmpty();
    set("newer", 20, 30);
    assertThat(recover("old")).isNotEmpty();
  }

  @Test
  void valueCodecRejectsTampering() {
    String value = ValueCodec.encode(K, "i1c2n3");
    assertThat(ValueCodec.decode(K, value)).contains("i1c2n3");
    assertThat(ValueCodec.decode("other", value)).isEmpty();
    assertThat(ValueCodec.decode(K, value.substring(0, value.length() - 1))).isEmpty();
    assertThat(ValueCodec.decode(K, "garbage")).isEmpty();
  }

  @Test
  void statsHelpers() {
    assertThat(CrashHarness.statsField("keys=3 recovery_ms=41 x=1", "recovery_ms")).isEqualTo(41);
    assertThat(CrashHarness.percentile(List.of(5L, 1L, 3L, 2L, 4L), 0.99)).isEqualTo(5);
    assertThat(CrashHarness.percentile(List.of(5L, 1L, 3L, 2L, 4L), 0.5)).isEqualTo(3);
    assertThat(CrashHarness.mean(List.of(1L, 2L, 3L))).isEqualTo(2.0);
  }
}
