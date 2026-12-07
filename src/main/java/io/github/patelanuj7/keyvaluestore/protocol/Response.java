package io.github.patelanuj7.keyvaluestore.protocol;

/** A server reply. {@link #line()} is the wire form, without the trailing newline. */
public sealed interface Response {

  String line();

  /** {@code OK}: a {@code SET} is durable. */
  record Ok() implements Response {
    @Override
    public String line() {
      return "OK";
    }
  }

  /** {@code VALUE <value>}. */
  record Value(String value) implements Response {
    @Override
    public String line() {
      return "VALUE " + value;
    }
  }

  /** {@code NOT_FOUND}. */
  record NotFound() implements Response {
    @Override
    public String line() {
      return "NOT_FOUND";
    }
  }

  /** {@code DELETED}: a {@code DEL} is durable. */
  record Deleted() implements Response {
    @Override
    public String line() {
      return "DELETED";
    }
  }

  /** {@code PONG}. */
  record Pong() implements Response {
    @Override
    public String line() {
      return "PONG";
    }
  }

  /** {@code STATS key=value ...}. */
  record Stats(String fields) implements Response {
    @Override
    public String line() {
      return "STATS " + fields;
    }
  }

  /** {@code BYE}, after which the server closes the connection. */
  record Bye() implements Response {
    @Override
    public String line() {
      return "BYE";
    }
  }

  /** {@code ERR <reason>}. */
  record Error(String reason) implements Response {
    @Override
    public String line() {
      return "ERR " + reason;
    }
  }
}
