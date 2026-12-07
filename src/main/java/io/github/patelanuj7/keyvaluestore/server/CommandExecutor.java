package io.github.patelanuj7.keyvaluestore.server;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.github.patelanuj7.keyvaluestore.protocol.Command;
import io.github.patelanuj7.keyvaluestore.protocol.Response;
import io.github.patelanuj7.keyvaluestore.store.DurableKvStore;
import io.github.patelanuj7.keyvaluestore.store.StorageException;
import java.lang.System.Logger.Level;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Runs a parsed {@link Command} against the store and turns the outcome into a {@link Response}.
 */
final class CommandExecutor {

  private static final System.Logger LOG = System.getLogger(CommandExecutor.class.getName());

  private final DurableKvStore store;
  private final Supplier<String> serverStats;

  CommandExecutor(DurableKvStore store, Supplier<String> serverStats) {
    this.store = store;
    this.serverStats = serverStats;
  }

  Response execute(Command command) {
    try {
      return switch (command) {
        case Command.Set s -> {
          store.set(s.key(), s.value().getBytes(UTF_8));
          yield new Response.Ok();
        }
        case Command.Get g -> {
          Optional<byte[]> value = store.get(g.key());
          yield value
              .<Response>map(v -> new Response.Value(new String(v, UTF_8)))
              .orElseGet(Response.NotFound::new);
        }
        case Command.Del d ->
            store.delete(d.key()) ? new Response.Deleted() : new Response.NotFound();
        case Command.Ping p -> new Response.Pong();
        case Command.Stats s -> new Response.Stats(stats());
        case Command.Quit q -> new Response.Bye();
      };
    } catch (IllegalArgumentException e) {
      return new Response.Error(e.getMessage());
    } catch (IllegalStateException e) {
      return new Response.Error("shutting down");
    } catch (StorageException e) {
      LOG.log(Level.ERROR, "storage failure", e);
      return new Response.Error("storage failure: " + e.getMessage());
    }
  }

  private String stats() {
    var recovery = store.recoveryReport();
    return ("keys=%d seq=%d wal_bytes=%d wal_syncs=%d snapshot_seq=%d snapshots=%d recovery_ms=%d"
            + " recovery_snapshot_seq=%d recovery_records=%d recovery_truncated_bytes=%d %s")
        .formatted(
            store.size(),
            store.lastSeq(),
            store.walBytes(),
            store.walSyncs(),
            store.lastSnapshotSeq(),
            store.snapshotsTaken(),
            recovery.duration().toMillis(),
            recovery.snapshotLastSeq(),
            recovery.recordsReplayed(),
            recovery.bytesTruncated(),
            serverStats.get());
  }
}
