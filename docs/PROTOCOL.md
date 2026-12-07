# Wire protocol

A line-based text protocol over TCP. Default port: **7379**.

## Framing

- Requests and replies are **UTF-8 lines**. Requests may end in `\n` or `\r\n`; replies end in `\n`.
- The longest request line accepted is **70 KiB** (71,680 bytes, excluding the terminator). The
  limit is enforced while reading, so the server never buffers more than that for one line. A longer
  line gets `ERR line too long (max 71680 bytes)` and the connection is closed, because the server
  cannot tell where the next request starts.
- A request that is not valid UTF-8 gets `ERR request is not valid UTF-8`; the connection stays open.
- Command names are case-insensitive. Keys are case-sensitive.
- Words are separated by **one** space.
- Requests are answered in order, one reply per request. Clients may pipeline.
- A connection that sends nothing for the idle timeout (default 5 minutes) gets `ERR idle timeout`
  and is closed.
- A final line without a terminator (the client disconnected mid-line) is discarded, never executed.

## Commands

| Request | Reply | Notes |
|---|---|---|
| `SET <key> <value>` | `OK` | `OK` means the write is durable (fsynced). |
| `GET <key>` | `VALUE <value>` or `NOT_FOUND` | |
| `DEL <key>` | `DELETED` or `NOT_FOUND` | `DELETED` means the delete is durable. |
| `PING` | `PONG` | |
| `STATS` | `STATS key=value ...` | See below. |
| `QUIT` | `BYE` | The server then closes the connection. |
| anything invalid | `ERR <reason>` | The reason is a single line of text. |

### Keys

1 to 256 bytes of UTF-8. No whitespace (including non-breaking and other Unicode spaces), no control
characters.

### Values

The value is **the rest of the line** after the single space that follows the key. It may contain
spaces and may be empty (`SET k ` with a trailing space sets the empty string; `SET k` without the
space is an error). Up to 64 KiB of UTF-8.

**Limitation:** a value cannot contain `\r` or `\n`, and it must be valid UTF-8, because the line is
the frame. Binary or multi-line values would need a length-prefixed variant
(`SET <key> <length>\n<bytes>`), which is a possible extension.

### STATS fields

| Field | Meaning |
|---|---|
| `keys` | keys currently stored |
| `seq` | sequence number of the last durable write |
| `wal_bytes` | size of the WAL segments on disk |
| `wal_syncs` | WAL fsyncs for writes since startup; with `--fsync=batch`, writes divided by syncs is the mean batch size |
| `snapshot_seq` | last seq covered by the newest snapshot |
| `snapshots` | snapshots written since the server started |
| `recovery_ms` | time the last startup spent recovering |
| `recovery_snapshot_seq` | last seq of the snapshot loaded at startup (0 if none) |
| `recovery_records` | WAL records replayed at startup |
| `recovery_truncated_bytes` | bytes of torn WAL tail removed at startup |
| `connections` | connections currently being served |
| `accepted` | connections accepted since start |
| `rejected` | connections refused with `ERR server busy` |

Fields may be added; clients should ignore ones they don't know.

## Errors that close the connection

| Reply | When |
|---|---|
| `ERR server busy` | Every worker thread is serving a connection and the wait queue is full. Sent immediately after accept. |
| `ERR line too long (max N bytes)` | A request line exceeded the limit. |
| `ERR idle timeout` | No request within the idle timeout. |

Every other `ERR` leaves the connection open.

## Example

```
$ printf 'SET greeting hello world\nGET greeting\nDEL greeting\nGET greeting\nQUIT\n' | nc localhost 7379
OK
VALUE hello world
DELETED
NOT_FOUND
BYE
```
