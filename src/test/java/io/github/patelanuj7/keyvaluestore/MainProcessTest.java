package io.github.patelanuj7.keyvaluestore;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.patelanuj7.keyvaluestore.client.KvClient;
import io.github.patelanuj7.keyvaluestore.testing.TestDir;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;

/**
 * Runs the real server as a child JVM and stops it with SIGTERM. Disabled on Windows, which has no
 * SIGTERM: {@code Process.destroy()} there is TerminateProcess, a hard kill that skips shutdown
 * hooks. CI runs this on Linux.
 */
@DisabledOnOs(OS.WINDOWS)
class MainProcessTest {

  @TestDir Path dir;

  @Test
  void sigtermShutsDownGracefullyWithExitCodeZero() throws Exception {
    String java = ProcessHandle.current().info().command().orElse("java");
    Path stderr = dir.resolve("stderr.txt");
    Process process =
        new ProcessBuilder(
                List.of(
                    java,
                    "-cp",
                    System.getProperty("java.class.path"),
                    Main.class.getName(),
                    "--port=0",
                    "--data-dir=" + dir.resolve("data")))
            .redirectError(stderr.toFile())
            .start();
    try {
      BufferedReader out =
          new BufferedReader(new InputStreamReader(process.getInputStream(), UTF_8));
      String ready = out.readLine();
      assertThat(ready).startsWith("READY port=");
      int port = Integer.parseInt(ready.substring("READY port=".length()));
      try (KvClient client = KvClient.connect("127.0.0.1", port, Duration.ofSeconds(10))) {
        client.set("k", "survives restart");
      }

      process.destroy(); // SIGTERM
      assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
      assertThat(process.exitValue()).isZero();
      assertThat(Files.readString(stderr)).contains("shut down cleanly");
    } finally {
      process.destroyForcibly();
    }
  }
}
