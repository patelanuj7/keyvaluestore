package io.github.patelanuj7.keyvaluestore.harness;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Every write the clients issued during one iteration, per key, with real-time intervals.
 *
 * <p>Each operation records when it was sent ({@code invokedAt}) and when its reply arrived ({@code
 * respondedAt}); an operation still waiting for its reply when the server was killed is <em>in
 * flight</em> and has no reply time. The state recovered from the previous iteration is the
 * <em>baseline</em>: one durable pseudo-operation per key that happened before everything else.
 */
final class History {

  enum Kind {
    SET,
    DELETE
  }

  enum Status {
    /** Sent, no reply yet. If still pending after the kill, the op was in flight. */
    PENDING,
    /** Reply {@code OK} / {@code DELETED}: the server said the write is durable. */
    ACKED,
    /** {@code DEL} that replied {@code NOT_FOUND}: nothing was written. */
    NO_OP,
    /** Reply was an error. Treated like in flight: it may or may not have happened. */
    FAILED
  }

  /** One write operation. Mutable fields are written by one client thread, read after it ends. */
  static final class Op {
    final String id;
    final String key;
    final Kind kind;
    final long invokedAt;
    volatile long respondedAt = Long.MAX_VALUE;
    volatile Status status = Status.PENDING;
    volatile boolean observedByRead;
    private final long epoch;

    Op(String id, String key, Kind kind, long invokedAt, long epoch) {
      this.epoch = epoch;
      this.id = id;
      this.key = key;
      this.kind = kind;
      this.invokedAt = invokedAt;
    }

    /** The server has confirmed this write happened: it was acknowledged or read back. */
    boolean knownDurable() {
      return status == Status.ACKED || observedByRead;
    }

    /** This op may have changed the key: everything except a {@code DEL} that found nothing. */
    boolean mayHaveWritten() {
      return status != Status.NO_OP;
    }

    @Override
    public String toString() {
      if (invokedAt == BASELINE_TIME) {
        return "%s %s (recovered in the previous iteration)".formatted(kind, id);
      }
      String reply =
          respondedAt == Long.MAX_VALUE ? "no reply" : "reply " + millis(respondedAt) + " ms";
      return "%s %s %s (sent %s ms, %s%s)"
          .formatted(
              kind,
              id,
              status,
              millis(invokedAt),
              reply,
              observedByRead ? ", observed by a read" : "");
    }

    private String millis(long nanos) {
      return String.format(java.util.Locale.ROOT, "%.3f", (nanos - epoch) / 1e6);
    }
  }

  /** Time stamp of the baseline: before every real operation. */
  static final long BASELINE_TIME = Long.MIN_VALUE + 1;

  private final Map<String, Queue<Op>> byKey = new ConcurrentHashMap<>();
  private final Map<String, Op> byId = new ConcurrentHashMap<>();
  private final Map<String, String> baselineOpId = new ConcurrentHashMap<>();

  /** Times in reports are shown relative to this, the moment the baseline was set. */
  private volatile long epoch = System.nanoTime();

  /** Records the state that the previous recovery produced; absent keys hold no value. */
  void resetBaseline(Map<String, Optional<String>> recovered) {
    epoch = System.nanoTime();
    byKey.clear();
    byId.clear();
    baselineOpId.clear();
    recovered.forEach(
        (key, value) -> {
          if (value.isPresent()) {
            String opId = ValueCodec.decode(key, value.get()).orElseThrow();
            Op baseline = new Op(opId, key, Kind.SET, BASELINE_TIME, epoch);
            baseline.respondedAt = BASELINE_TIME;
            baseline.status = Status.ACKED;
            add(baseline);
            baselineOpId.put(key, opId);
          }
        });
  }

  /** Returns {@code true} if the baseline has no value for {@code key}. */
  boolean baselineAbsent(String key) {
    return !baselineOpId.containsKey(key);
  }

  Op begin(String id, String key, Kind kind, long now) {
    Op op = new Op(id, key, kind, now, epoch);
    add(op);
    return op;
  }

  private void add(Op op) {
    byKey.computeIfAbsent(op.key, k -> new ConcurrentLinkedQueue<>()).add(op);
    byId.put(op.id, op);
  }

  Op byId(String id) {
    return byId.get(id);
  }

  List<Op> ops(String key) {
    Queue<Op> ops = byKey.get(key);
    return ops == null ? List.of() : new ArrayList<>(ops);
  }

  long acknowledgedWrites() {
    return byId.values().stream()
        .filter(op -> op.invokedAt != BASELINE_TIME && op.status == Status.ACKED)
        .count();
  }
}
