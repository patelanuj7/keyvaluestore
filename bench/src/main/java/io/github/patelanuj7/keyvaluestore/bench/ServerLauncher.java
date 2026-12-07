package io.github.patelanuj7.keyvaluestore.bench;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Runs the server in a child JVM for a benchmark, so the load generator does not share its CPU
 * budget accounting or GC with it.
 */
final class ServerLauncher implements AutoCloseable {

  private final Process process;
  private final int port;

  private ServerLauncher(Process process, int port) {
    this.process = process;
    this.port = port;
  }

  static ServerLauncher start(Path dataDir, List<String> serverArgs, Path stderrLog)
      throws Exception {
    String java = ProcessHandle.current().info().command().orElse("java");
    List<String> command = new ArrayList<>();
    command.add(java);
    command.add("-Xmx4g");
    command.add("-cp");
    command.add(System.getProperty("java.class.path"));
    command.add("io.github.patelanuj7.keyvaluestore.Main");
    command.add("--port=0");
    command.add("--data-dir=" + dataDir);
    command.addAll(serverArgs);
    Process process = new ProcessBuilder(command).redirectError(stderrLog.toFile()).start();
    CompletableFuture<Integer> ready = new CompletableFuture<>();
    Thread pump =
        new Thread(
            () -> {
              try (BufferedReader in =
                  new BufferedReader(new InputStreamReader(process.getInputStream(), UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) {
                  if (line.startsWith("READY port=")) {
                    ready.complete(Integer.parseInt(line.substring("READY port=".length())));
                  }
                }
              } catch (IOException e) {
                ready.completeExceptionally(e);
              } finally {
                ready.completeExceptionally(new IOException("server exited before READY"));
              }
            },
            "server-stdout");
    pump.setDaemon(true);
    pump.start();
    try {
      return new ServerLauncher(process, ready.get(120, TimeUnit.SECONDS));
    } catch (Exception e) {
      process.destroyForcibly().waitFor();
      throw e;
    }
  }

  int port() {
    return port;
  }

  @Override
  public void close() {
    // A graceful stop (SIGTERM on Unix) lets the server fsync and release its directory lock.
    process.destroy();
    try {
      if (!process.waitFor(30, TimeUnit.SECONDS)) {
        process.destroyForcibly().waitFor();
      }
    } catch (InterruptedException e) {
      process.destroyForcibly();
      Thread.currentThread().interrupt();
    }
  }
}
