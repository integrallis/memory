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
package com.integrallis.memory.bench.reader;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

/**
 * Starts the local reader ({@link LocalReaderServer}) and prints the two variables the harness
 * reads. {@code ./gradlew :memory-bench:localReader -PreaderModel=<coordinate>} runs it.
 *
 * <pre>
 *   --model &lt;coordinate&gt;         the generation model's ModelJars marker coordinate (required)
 *   --embed-model &lt;coordinate&gt;   an embedding model to serve on /v1/embeddings
 *   --host 127.0.0.1             a loopback IP literal; any other address is refused
 *   --port 8089                  0 for any free port
 *   --max-context 0              the generation model's per-load context bound; 0 sets none
 *   --default-max-tokens 1024    the completion budget when a request names none
 * </pre>
 */
public final class LocalReader {

  private LocalReader() {}

  /**
   * Runs until the process is stopped.
   *
   * @param args the options above
   * @throws Exception when the model cannot be opened or the port bound
   */
  public static void main(String[] args) throws Exception {
    var options = parse(args);
    var model = options.get("model");
    if (model == null || model.isBlank()) {
      throw new IllegalArgumentException(
          "--model <ModelJars marker coordinate> is required (the generation model to serve)");
    }
    var chat =
        ModelJarsReader.open(model, Integer.parseInt(options.getOrDefault("max-context", "0")));
    var embed = options.get("embed-model");
    var embeddings =
        embed == null || embed.isBlank() ? null : ModelJarsReader.openEmbeddings(embed);
    var server =
        LocalReaderServer.start(
            options.getOrDefault("host", "127.0.0.1"),
            Integer.parseInt(options.getOrDefault("port", "8089")),
            chat,
            embeddings,
            Integer.parseInt(options.getOrDefault("default-max-tokens", "1024")));
    System.out.println("[local-reader] serving " + chat.id() + " (" + chat.route() + ")");
    if (embeddings != null) {
      System.out.println("[local-reader] embeddings " + embeddings.id());
    }
    System.out.println("[local-reader] for the harness:");
    System.out.println("  export MEMORY_BENCH_LOCAL_BASE_URL=" + server.baseUrl());
    System.out.println("  export MEMORY_BENCH_LOCAL_MODEL=local:" + chat.id());
    if (embeddings != null) {
      System.out.println("  export MEMORY_BENCH_LOCAL_EMBED_MODEL=local:" + embeddings.id());
    }
    System.out.flush();
    var stopped = new CountDownLatch(1);
    Runtime.getRuntime()
        .addShutdownHook(
            new Thread(
                () -> {
                  server.close();
                  chat.close();
                  if (embeddings != null) {
                    embeddings.close();
                  }
                  stopped.countDown();
                }));
    stopped.await();
  }

  static Map<String, String> parse(String[] args) {
    var out = new LinkedHashMap<String, String>();
    for (int i = 0; i < args.length; i++) {
      var arg = args[i];
      if (!arg.startsWith("--") || i + 1 >= args.length) {
        throw new IllegalArgumentException("expected --name value pairs, got '" + arg + "'");
      }
      var name = arg.substring(2);
      if (!java.util.Set.of(
              "model", "embed-model", "host", "port", "max-context", "default-max-tokens")
          .contains(name)) {
        throw new IllegalArgumentException("unknown option --" + name);
      }
      out.put(name, args[++i]);
    }
    return out;
  }
}
