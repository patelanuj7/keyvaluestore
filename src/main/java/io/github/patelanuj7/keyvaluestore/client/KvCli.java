package io.github.patelanuj7.keyvaluestore.client;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * {@code kvcli}: an interactive client. Reads request lines from standard input, sends each to the
 * server and prints the reply.
 *
 * <pre>
 * kvcli [--host=127.0.0.1] [--port=7379]
 * </pre>
 */
public final class KvCli {

  private KvCli() {}

  public static void main(String[] args) throws IOException {
    String host = "127.0.0.1";
    int port = 7379;
    for (String arg : args) {
      if (arg.startsWith("--host=")) {
        host = arg.substring("--host=".length());
      } else if (arg.startsWith("--port=")) {
        port = Integer.parseInt(arg.substring("--port=".length()));
      } else {
        System.err.println("usage: kvcli [--host=HOST] [--port=PORT]");
        System.exit(2);
      }
    }
    boolean interactive = System.console() != null;
    boolean firstLine = true;
    try (KvClient client = KvClient.connect(host, port, Duration.ZERO);
        BufferedReader in =
            new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
      while (true) {
        if (interactive) {
          System.out.print(host + ":" + port + "> ");
          System.out.flush();
        }
        String line = in.readLine();
        if (line == null) {
          return;
        }
        if (firstLine && line.startsWith("﻿")) {
          line = line.substring(1); // byte-order mark added by some shells (e.g. PowerShell pipes)
        }
        firstLine = false;
        if (line.isBlank()) {
          continue;
        }
        String reply = client.call(line);
        System.out.println(reply);
        if (reply.equals("BYE")) {
          return;
        }
      }
    }
  }
}
