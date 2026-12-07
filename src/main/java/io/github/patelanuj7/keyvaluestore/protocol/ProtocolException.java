package io.github.patelanuj7.keyvaluestore.protocol;

/** A request that does not follow the protocol. The message is sent back as {@code ERR}. */
public final class ProtocolException extends Exception {
  private static final long serialVersionUID = 1L;

  public ProtocolException(String message) {
    super(message);
  }
}
