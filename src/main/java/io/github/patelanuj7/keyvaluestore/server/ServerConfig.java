package io.github.patelanuj7.keyvaluestore.server;

import java.time.Duration;
import java.util.Objects;

/**
 * Server settings.
 *
 * @param port TCP port; 0 picks a free one
 * @param threads worker threads, which is also the maximum number of connections served at once
 * @param queueCapacity accepted connections that may wait for a free worker; 0 means none, so a
 *     connection that arrives when every worker is busy is rejected at once
 * @param idleTimeout how long a connection may sit without sending a request before it is closed
 * @param maxLineBytes longest request line accepted
 * @param shutdownGrace how long graceful shutdown waits for in-flight commands
 */
public record ServerConfig(
    int port,
    int threads,
    int queueCapacity,
    Duration idleTimeout,
    int maxLineBytes,
    Duration shutdownGrace) {

  /** Default port. */
  public static final int DEFAULT_PORT = 7379;

  /** Default maximum line: 70 KiB, enough for a 64 KiB value plus command and key. */
  public static final int DEFAULT_MAX_LINE_BYTES = 70 * 1024;

  public ServerConfig {
    Objects.requireNonNull(idleTimeout, "idleTimeout");
    Objects.requireNonNull(shutdownGrace, "shutdownGrace");
    if (port < 0 || port > 65535) {
      throw new IllegalArgumentException("bad port " + port);
    }
    if (threads < 1) {
      throw new IllegalArgumentException("threads must be >= 1");
    }
    if (queueCapacity < 0) {
      throw new IllegalArgumentException("queueCapacity must be >= 0");
    }
    if (maxLineBytes < 64) {
      throw new IllegalArgumentException("maxLineBytes must be >= 64");
    }
  }

  public static ServerConfig defaults() {
    return new ServerConfig(
        DEFAULT_PORT, 64, 0, Duration.ofMinutes(5), DEFAULT_MAX_LINE_BYTES, Duration.ofSeconds(10));
  }

  public ServerConfig withPort(int port) {
    return new ServerConfig(port, threads, queueCapacity, idleTimeout, maxLineBytes, shutdownGrace);
  }

  public ServerConfig withThreads(int threads) {
    return new ServerConfig(port, threads, queueCapacity, idleTimeout, maxLineBytes, shutdownGrace);
  }

  public ServerConfig withQueueCapacity(int queueCapacity) {
    return new ServerConfig(port, threads, queueCapacity, idleTimeout, maxLineBytes, shutdownGrace);
  }

  public ServerConfig withIdleTimeout(Duration idleTimeout) {
    return new ServerConfig(port, threads, queueCapacity, idleTimeout, maxLineBytes, shutdownGrace);
  }

  public ServerConfig withMaxLineBytes(int maxLineBytes) {
    return new ServerConfig(port, threads, queueCapacity, idleTimeout, maxLineBytes, shutdownGrace);
  }

  public ServerConfig withShutdownGrace(Duration shutdownGrace) {
    return new ServerConfig(port, threads, queueCapacity, idleTimeout, maxLineBytes, shutdownGrace);
  }
}
