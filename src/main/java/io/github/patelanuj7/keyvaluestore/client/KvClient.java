package io.github.patelanuj7.keyvaluestore.client;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.github.patelanuj7.keyvaluestore.protocol.LineReader;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Duration;
import java.util.Optional;

/**
 * A minimal blocking client for the line protocol. One request at a time per client; not
 * thread-safe. Used by {@code kvcli}, the crash harness and the load generator.
 */
public final class KvClient implements Closeable {

  /** The server replied {@code ERR ...}. */
  public static final class ServerErrorException extends IOException {
    private static final long serialVersionUID = 1L;

    public ServerErrorException(String reason) {
      super(reason);
    }
  }

  private final Socket socket;
  private final LineReader reader;
  private final OutputStream out;

  private KvClient(Socket socket) throws IOException {
    this.socket = socket;
    this.reader = new LineReader(socket.getInputStream(), 1 << 20);
    this.out = new BufferedOutputStream(socket.getOutputStream(), 1 << 16);
  }

  /** Connects to {@code host:port}. A zero timeout means "wait forever" for replies. */
  public static KvClient connect(String host, int port, Duration timeout) throws IOException {
    Socket socket = new Socket();
    try {
      socket.connect(new InetSocketAddress(host, port), (int) timeout.toMillis());
      socket.setSoTimeout((int) timeout.toMillis());
      socket.setTcpNoDelay(true);
      return new KvClient(socket);
    } catch (IOException e) {
      socket.close();
      throw e;
    }
  }

  /** Sends one raw request line and returns the raw reply line. */
  public String call(String requestLine) throws IOException {
    out.write(requestLine.getBytes(UTF_8));
    out.write('\n');
    out.flush();
    String reply = reader.readLine();
    if (reply == null) {
      throw new IOException("connection closed by server");
    }
    return reply;
  }

  /** {@code SET}; returns once the server acknowledged the write as durable. */
  public void set(String key, String value) throws IOException {
    expect(call("SET " + key + " " + value), "OK");
  }

  /** {@code GET}. */
  public Optional<String> get(String key) throws IOException {
    String reply = call("GET " + key);
    if (reply.equals("NOT_FOUND")) {
      return Optional.empty();
    }
    if (reply.startsWith("VALUE ")) {
      return Optional.of(reply.substring("VALUE ".length()));
    }
    throw unexpected(reply);
  }

  /** {@code DEL}; returns whether the key existed. */
  public boolean delete(String key) throws IOException {
    String reply = call("DEL " + key);
    return switch (reply) {
      case "DELETED" -> true;
      case "NOT_FOUND" -> false;
      default -> throw unexpected(reply);
    };
  }

  /** {@code PING}. */
  public void ping() throws IOException {
    expect(call("PING"), "PONG");
  }

  /** {@code STATS}; returns the {@code key=value} fields. */
  public String stats() throws IOException {
    String reply = call("STATS");
    if (!reply.startsWith("STATS ")) {
      throw unexpected(reply);
    }
    return reply.substring("STATS ".length());
  }

  @Override
  public void close() throws IOException {
    socket.close();
  }

  private static void expect(String reply, String expected) throws IOException {
    if (!reply.equals(expected)) {
      throw unexpected(reply);
    }
  }

  private static IOException unexpected(String reply) {
    if (reply.startsWith("ERR ")) {
      return new ServerErrorException(reply.substring(4));
    }
    return new IOException("unexpected reply: " + reply);
  }
}
