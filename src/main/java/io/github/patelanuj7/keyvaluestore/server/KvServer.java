package io.github.patelanuj7.keyvaluestore.server;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.github.patelanuj7.keyvaluestore.store.DurableKvStore;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.System.Logger.Level;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A TCP server for the line protocol in {@code docs/PROTOCOL.md}.
 *
 * <p>One thread accepts connections and hands each to a fixed-size worker pool; a worker serves its
 * connection until the client leaves (thread per connection). The pool's queue is bounded. When
 * every worker is busy and the queue is full, the new connection gets {@code ERR server busy} and
 * is closed straight away. Rejecting is better than queueing without limit: an unbounded queue
 * turns overload into ever-growing latency and memory use, while a fast, explicit refusal lets the
 * client back off or try another node.
 *
 * <p>The server does not own the store; the caller closes it after {@link #close()}.
 */
public final class KvServer implements AutoCloseable {

  private static final System.Logger LOG = System.getLogger(KvServer.class.getName());

  private final ServerConfig config;
  private final ServerSocket serverSocket;
  private final ThreadPoolExecutor workers;
  private final CommandExecutor executor;
  private final Thread acceptThread;
  private final Set<ConnectionHandler> connections = ConcurrentHashMap.newKeySet();
  private final AtomicBoolean closing = new AtomicBoolean();
  private final AtomicInteger active = new AtomicInteger();
  private final AtomicLong accepted = new AtomicLong();
  private final AtomicLong rejected = new AtomicLong();

  private KvServer(DurableKvStore store, ServerConfig config, ServerSocket serverSocket) {
    this.config = config;
    this.serverSocket = serverSocket;
    BlockingQueue<Runnable> queue =
        config.queueCapacity() == 0
            ? new SynchronousQueue<>()
            : new ArrayBlockingQueue<>(config.queueCapacity());
    AtomicInteger workerIds = new AtomicInteger();
    this.workers =
        new ThreadPoolExecutor(
            config.threads(),
            config.threads(),
            0,
            TimeUnit.MILLISECONDS,
            queue,
            r -> new Thread(r, "kv-conn-" + workerIds.incrementAndGet()),
            new ThreadPoolExecutor.AbortPolicy());
    this.executor = new CommandExecutor(store, this::stats);
    this.acceptThread = new Thread(this::acceptLoop, "kv-accept");
  }

  /** Binds to {@code config.port()} and starts accepting connections. */
  public static KvServer start(DurableKvStore store, ServerConfig config) throws IOException {
    ServerSocket socket = new ServerSocket();
    socket.setReuseAddress(true);
    socket.bind(new InetSocketAddress(config.port()), 128);
    KvServer server = new KvServer(store, config, socket);
    server.workers.prestartAllCoreThreads();
    server.acceptThread.start();
    LOG.log(Level.INFO, "listening on port {0}", server.port());
    return server;
  }

  /** The port the server is listening on. */
  public int port() {
    return serverSocket.getLocalPort();
  }

  private void acceptLoop() {
    while (!closing.get()) {
      Socket socket;
      try {
        socket = serverSocket.accept();
      } catch (SocketException e) {
        return; // server socket closed by close()
      } catch (IOException e) {
        LOG.log(Level.WARNING, "accept failed", e);
        continue;
      }
      accepted.incrementAndGet();
      ConnectionHandler[] self = new ConnectionHandler[1];
      self[0] =
          new ConnectionHandler(
              socket,
              config,
              executor,
              () -> {
                connections.remove(self[0]);
                active.decrementAndGet();
              });
      connections.add(self[0]);
      active.incrementAndGet();
      try {
        workers.execute(self[0]);
      } catch (RejectedExecutionException e) {
        connections.remove(self[0]);
        active.decrementAndGet();
        rejected.incrementAndGet();
        rejectBusy(socket);
      }
    }
  }

  private static void rejectBusy(Socket socket) {
    try (socket;
        OutputStream out = socket.getOutputStream()) {
      out.write("ERR server busy\n".getBytes(UTF_8));
      out.flush();
    } catch (IOException ignored) {
      // The client is gone already.
    }
  }

  private String stats() {
    return "connections=%d accepted=%d rejected=%d"
        .formatted(active.get(), accepted.get(), rejected.get());
  }

  /**
   * Shuts down gracefully: stops accepting, closes idle connections, lets commands in flight finish
   * and reply (up to {@link ServerConfig#shutdownGrace()}), then closes whatever is left.
   */
  @Override
  public void close() {
    if (!closing.compareAndSet(false, true)) {
      return;
    }
    try {
      serverSocket.close();
      acceptThread.join();
    } catch (IOException e) {
      LOG.log(Level.WARNING, "error closing server socket", e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    connections.forEach(ConnectionHandler::stop);
    workers.shutdown();
    try {
      if (!workers.awaitTermination(config.shutdownGrace().toMillis(), TimeUnit.MILLISECONDS)) {
        LOG.log(Level.WARNING, "commands still running after the grace period; closing them");
        connections.forEach(ConnectionHandler::closeSocket);
        workers.shutdownNow();
        workers.awaitTermination(5, TimeUnit.SECONDS);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    LOG.log(Level.INFO, "server stopped");
  }
}
