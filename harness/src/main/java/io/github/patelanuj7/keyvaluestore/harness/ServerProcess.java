package io.github.patelanuj7.keyvaluestore.harness;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The server under test, running as a separate JVM: the same {@code java} executable and class path
 * as the harness, so it works unchanged on Linux, macOS and Windows.
 *
 * <p>{@link #kill()} uses {@link Process#destroyForcibly()}: {@code SIGKILL} on Linux and macOS,
 * {@code TerminateProcess} on Windows. Both end the process at once without running any of its
 * code, which is what a crash looks like to the files on disk.
 */
final class ServerProcess {

  private static final String MAIN_CLASS = "io.github.patelanuj7.keyvaluestore.Main";

  private final Process process;
  private final int port;
  private final Path stdoutLog;
  private final Path stderrLog;

  private ServerProcess(Process process, int port, Path stdoutLog, Path stderrLog) {
    this.process = process;
    this.port = port;
    this.stdoutLog = stdoutLog;
    this.stderrLog = stderrLog;
  }

  /** Starts the server on {@code dataDir} and waits until it prints its READY line. */
  static ServerProcess start(Path dataDir, List<String> serverArgs, Path logPrefix, long timeoutMs)
      throws IOException, InterruptedException {
    String java = ProcessHandle.current().info().command().orElse("java");
    List<String> command = new ArrayList<>();
    command.add(java);
    command.add("-cp");
    command.add(System.getProperty("java.class.path"));
    command.add(MAIN_CLASS);
    command.add("--port=0");
    command.add("--data-dir=" + dataDir);
    command.addAll(serverArgs);

    Path stdoutLog = Path.of(logPrefix + ".out");
    Path stderrLog = Path.of(logPrefix + ".err");
    Process process = new ProcessBuilder(command).redirectError(stderrLog.toFile()).start();

    CompletableFuture<Integer> ready = new CompletableFuture<>();
    Thread pump =
        new Thread(
            () -> {
              try (BufferedReader in =
                      new BufferedReader(new InputStreamReader(process.getInputStream(), UTF_8));
                  Writer log = Files.newBufferedWriter(stdoutLog, UTF_8)) {
                String line;
                while ((line = in.readLine()) != null) {
                  log.write(line);
                  log.write(System.lineSeparator());
                  log.flush();
                  if (line.startsWith("READY port=")) {
                    ready.complete(Integer.parseInt(line.substring("READY port=".length())));
                  }
                }
              } catch (IOException | RuntimeException e) {
                ready.completeExceptionally(e);
              } finally {
                ready.completeExceptionally(new IOException("server exited before READY"));
              }
            },
            "server-stdout");
    pump.setDaemon(true);
    pump.start();

    try {
      int port = ready.get(timeoutMs, TimeUnit.MILLISECONDS);
      return new ServerProcess(process, port, stdoutLog, stderrLog);
    } catch (ExecutionException | TimeoutException e) {
      process.destroyForcibly().waitFor();
      throw new IOException(
          "server did not become ready (exit "
              + (process.isAlive() ? "n/a" : process.exitValue())
              + "); stderr: "
              + tail(stderrLog),
          e);
    }
  }

  int port() {
    return port;
  }

  Path stdoutLog() {
    return stdoutLog;
  }

  Path stderrLog() {
    return stderrLog;
  }

  /** Kills the process without warning and waits until it is gone. */
  void kill() throws InterruptedException {
    process.destroyForcibly();
    process.waitFor();
  }

  static String tail(Path log) {
    try {
      List<String> lines = Files.readAllLines(log, UTF_8);
      return String.join("\n", lines.subList(Math.max(0, lines.size() - 30), lines.size()));
    } catch (IOException e) {
      return "<unreadable: " + e + ">";
    }
  }
}
