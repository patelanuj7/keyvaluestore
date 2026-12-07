package io.github.patelanuj7.keyvaluestore.protocol;

/** A parsed client request. See {@code docs/PROTOCOL.md}. */
public sealed interface Command {

  /** {@code SET <key> <value>}. The value is UTF-8 text and may contain spaces. */
  record Set(String key, String value) implements Command {}

  /** {@code GET <key>}. */
  record Get(String key) implements Command {}

  /** {@code DEL <key>}. */
  record Del(String key) implements Command {}

  /** {@code PING}. */
  record Ping() implements Command {}

  /** {@code STATS}. */
  record Stats() implements Command {}

  /** {@code QUIT}. */
  record Quit() implements Command {}
}
