package io.github.patelanuj7.keyvaluestore.server;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.github.patelanuj7.keyvaluestore.protocol.CommandParser;
import io.github.patelanuj7.keyvaluestore.protocol.LineReader;
import io.github.patelanuj7.keyvaluestore.protocol.ProtocolException;
import io.github.patelanuj7.keyvaluestore.protocol.Response;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;

/**
 * Serves one client connection on a worker thread: read a line, execute it, write the reply,
 * repeat. Malformed input gets an {@code ERR} reply and never ends the server; an over-long line or
 * an idle timeout gets an {@code ERR} reply and closes the connection.
 *
 * <p>Shutdown cooperates with {@link #stop()}: a connection waiting for input is closed at once,
 * while one executing a command finishes it, sends the reply and then closes.
 */
final class ConnectionHandler implements Runnable {

  private final Socket socket;
  private final ServerConfig config;
  private final CommandExecutor executor;
  private final Runnable onExit;
  private final Object state = new Object();
  private boolean busy; // guarded by state
  private boolean stopping; // guarded by state

  ConnectionHandler(Socket socket, ServerConfig config, CommandExecutor executor, Runnable onExit) {
    this.socket = socket;
    this.config = config;
    this.executor = executor;
    this.onExit = onExit;
  }

  @Override
  public void run() {
    try (socket) {
      socket.setSoTimeout((int) Math.min(Integer.MAX_VALUE, config.idleTimeout().toMillis()));
      socket.setTcpNoDelay(true);
      LineReader reader = new LineReader(socket.getInputStream(), config.maxLineBytes());
      OutputStream out = new BufferedOutputStream(socket.getOutputStream(), 8192);
      serve(reader, out);
    } catch (IOException e) {
      // The client went away or the socket was closed during shutdown. Nothing to report.
    } finally {
      onExit.run();
    }
  }

  private void serve(LineReader reader, OutputStream out) throws IOException {
    while (true) {
      String line;
      try {
        line = reader.readLine();
      } catch (SocketTimeoutException e) {
        send(out, new Response.Error("idle timeout"));
        return;
      } catch (LineReader.LineTooLongException e) {
        send(out, new Response.Error("line too long (max " + config.maxLineBytes() + " bytes)"));
        return;
      } catch (LineReader.MalformedLineException e) {
        send(out, new Response.Error("request is not valid UTF-8"));
        continue;
      }
      if (line == null || !beginCommand()) {
        return;
      }
      Response response;
      try {
        response = executor.execute(CommandParser.parse(line));
      } catch (ProtocolException e) {
        response = new Response.Error(e.getMessage());
      }
      send(out, response);
      if (!endCommand() || response instanceof Response.Bye) {
        return;
      }
    }
  }

  /** Marks the connection busy, unless shutdown has begun. */
  private boolean beginCommand() {
    synchronized (state) {
      if (stopping) {
        return false;
      }
      busy = true;
      return true;
    }
  }

  /** Marks the connection idle; returns {@code false} if it should now close for shutdown. */
  private boolean endCommand() {
    synchronized (state) {
      busy = false;
      return !stopping;
    }
  }

  /** Asks the connection to close: now if it is idle, after its current command otherwise. */
  void stop() {
    synchronized (state) {
      stopping = true;
      if (!busy) {
        closeSocket();
      }
    }
  }

  /** Closes the socket regardless of state. */
  void closeSocket() {
    try {
      socket.close();
    } catch (IOException ignored) {
      // Already closing.
    }
  }

  private static void send(OutputStream out, Response response) throws IOException {
    out.write(response.line().getBytes(UTF_8));
    out.write('\n');
    out.flush();
  }
}
