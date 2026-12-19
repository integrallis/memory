/*
 * Copyright 2026 Integrallis Software, LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.integrallis.memory.cli;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jline.terminal.TerminalBuilder;
import org.jline.terminal.impl.ExternalTerminal;
import tools.jackson.databind.json.JsonMapper;

/** Qualification instrumentation; not part of the shipped CLI. */
public final class ShellStartupProbe {
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private ShellStartupProbe() {}

  private static final class Screen extends OutputStream {
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private long start;
    private long prompt;
    private int previous;

    synchronized void start() {
      start = System.nanoTime();
    }

    @Override
    public synchronized void write(int value) {
      bytes.write(value);
      if (start != 0 && prompt == 0 && previous == '>' && value == ' ') {
        prompt = System.nanoTime();
      }
      previous = value;
    }

    synchronized long elapsed() {
      if (prompt == 0) {
        throw new IllegalStateException("No prompt observed: " + bytes.toString(StandardCharsets.UTF_8));
      }
      return prompt - start;
    }

    synchronized String text() {
      return bytes.toString(StandardCharsets.UTF_8);
    }
  }

  @SuppressWarnings("deprecation") // JLine's headless/nested-terminal hook, also used by integration tests.
  public static void main(String[] args) throws IOException {
    var root = Path.of(args[0]);
    var fork = Integer.parseInt(args[1]);
    var source = args[2];
    Files.createDirectories(root);
    for (var iteration = 0; iteration < 26; iteration++) {
      var home = root.resolve("session-" + iteration);
      Files.createDirectories(home);
      var opens = new AtomicInteger();
      var embedders = new EmbedderSource(EmbedderSource.DEFAULT_COORDINATE, () -> {
        opens.incrementAndGet();
        throw new AssertionError("Startup opened an embedder");
      }, true, EmbedderSource.modelJars().identity());
      var rerankers = new RerankerSource(RerankerSource.DEFAULT_MODEL, () -> {
        opens.incrementAndGet();
        throw new AssertionError("Startup opened a reranker");
      }, true);
      var out = new ByteArrayOutputStream();
      var err = new ByteArrayOutputStream();
      var screen = new Screen();
      var env = new CliEnvironment(Map.of("MEMORY_HOME", home.toString()), home,
          "startup-user", new PrintStream(out, true, StandardCharsets.UTF_8),
          new PrintStream(err, true, StandardCharsets.UTF_8), embedders, rerankers);
      var utc = Instant.now();
      int code;
      long total;
      try (var terminal = new ExternalTerminal("startup", "xterm",
          new ByteArrayInputStream("exit\n".getBytes(StandardCharsets.UTF_8)), screen, StandardCharsets.UTF_8)) {
        TerminalBuilder.setTerminalOverride(terminal);
        try {
          screen.start();
          code = MemoryCli.run(env, "shell");
          total = System.nanoTime() - screen.start;
        } finally {
          TerminalBuilder.setTerminalOverride(null);
        }
      }
      var row = new java.util.LinkedHashMap<String, Object>();
      row.put("source", source);
      row.put("fork", fork);
      row.put("iteration", iteration);
      row.put("phase", iteration == 0 ? "first-use" : iteration <= 5 ? "warmup" : "measured");
      row.put("utc", utc.toString());
      row.put("promptNs", screen.elapsed());
      row.put("totalNs", total);
      row.put("exit", code);
      row.put("modelOpens", opens.get());
      row.put("goodbye", out.toString(StandardCharsets.UTF_8).contains("goodbye"));
      row.put("noErrors", err.size() == 0);
      row.put("storeCreated", Files.isDirectory(home.resolve("store")));
      row.put("promptContext", screen.text().contains("default/startup-user @ embedded:" + home.resolve("store")));
      row.put("jvmArgs", ManagementFactory.getRuntimeMXBean().getInputArguments());
      System.out.println(JSON.writeValueAsString(row));
    }
  }
}
