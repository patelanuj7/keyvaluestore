package io.github.patelanuj7.keyvaluestore.harness;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Decides whether the state recovered after a crash is consistent with what clients were told.
 *
 * <p>For each key, the recovered value (or its absence) must have been produced by some write
 * {@code W} that is not <em>superseded</em>. {@code W} is superseded if another write {@code W'} to
 * the same key is known to be durable (acknowledged, or read back by a client) and was sent
 * <em>after</em> {@code W}'s reply arrived. In that case {@code W'} must come after {@code W} in
 * any valid order, so recovering {@code W}'s value means {@code W'} was lost.
 *
 * <p>This generalizes "the value equals the last acknowledged write or a write in flight after it"
 * to concurrent clients writing the same keys, where two overlapping writes can take effect in
 * either order. An in-flight write never replied, so it can never be superseded and is always an
 * acceptable outcome. Absence is produced by a {@code DEL} that may have deleted something, or by
 * the baseline when the key had no value.
 */
final class Verifier {

  private Verifier() {}

  record Violation(String key, String recovered, String explanation) {}

  static List<Violation> check(History history, Map<String, Optional<String>> recovered) {
    List<Violation> violations = new ArrayList<>();
    recovered.forEach(
        (key, value) -> {
          String problem = checkKey(history, key, value);
          if (problem != null) {
            violations.add(new Violation(key, value.orElse("<absent>"), problem));
          }
        });
    return violations;
  }

  private static String checkKey(History history, String key, Optional<String> value) {
    List<History.Op> ops = history.ops(key);
    History.Op lastDurable =
        ops.stream()
            .filter(History.Op::knownDurable)
            .filter(History.Op::mayHaveWritten)
            .max(Comparator.comparingLong(op -> op.invokedAt))
            .orElse(null);
    long mustNotPrecede = lastDurable == null ? History.BASELINE_TIME - 1 : lastDurable.invokedAt;

    long bestReply;
    if (value.isPresent()) {
      Optional<String> opId = ValueCodec.decode(key, value.get());
      if (opId.isEmpty()) {
        return "value is malformed or belongs to another key";
      }
      History.Op writer = history.byId(opId.get());
      if (writer == null || !writer.key.equals(key) || writer.kind != History.Kind.SET) {
        return "value " + opId.get() + " was never written to this key in this iteration";
      }
      bestReply = writer.respondedAt;
    } else {
      bestReply =
          ops.stream()
              .filter(op -> op.kind == History.Kind.DELETE && op.mayHaveWritten())
              .mapToLong(op -> op.respondedAt)
              .max()
              .orElse(Long.MIN_VALUE);
      if (history.baselineAbsent(key)) {
        bestReply = Math.max(bestReply, History.BASELINE_TIME);
      }
      if (bestReply == Long.MIN_VALUE) {
        return "key is missing but no delete could have removed it; writes: " + describe(ops);
      }
    }
    if (bestReply < mustNotPrecede) {
      return "lost write: %s was durable and sent after the recovered state's writer replied;"
              .formatted(lastDurable)
          + " writes: "
          + describe(ops);
    }
    return null;
  }

  private static String describe(List<History.Op> ops) {
    List<String> lines = ops.stream().map(History.Op::toString).toList();
    return lines.size() <= 12
        ? lines.toString()
        : lines.subList(lines.size() - 12, lines.size()) + " (last 12 of " + lines.size() + ")";
  }
}
