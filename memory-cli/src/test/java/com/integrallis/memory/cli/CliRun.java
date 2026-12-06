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

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * One in-process invocation of the CLI: its exit code and both streams, captured.
 *
 * @param exit the exit code
 * @param out what was written to stdout
 * @param err what was written to stderr
 */
public record CliRun(int exit, String out, String err) {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  /**
   * The embedder every in-process run uses: a bag of hashed words, deterministic and model-free, so
   * a query sharing words with a memory lands near it. No test loads weights.
   */
  public static final EmbedderSource STUB_EMBEDDER =
      EmbedderSource.of("stub (hashed words)", new BagOfWords());

  /** Words hashed into 32 dimensions. */
  public static final class BagOfWords implements com.integrallis.memory.api.inference.Embedder {
    @Override
    public float[] embed(String text) {
      var vector = new float[32];
      for (var word : text.toLowerCase(java.util.Locale.ROOT).split("\\W+")) {
        if (!word.isEmpty()) {
          vector[Math.floorMod(word.hashCode(), 32)] += 1;
        }
      }
      return vector;
    }

    @Override
    public int dimension() {
      return 32;
    }
  }

  /**
   * Runs the CLI with {@code home} as its home, the given variables, and OS user {@code jordan}.
   */
  public static CliRun in(Path home, Map<String, String> variables, String... args) {
    return in(home, variables, STUB_EMBEDDER, RerankerSource.modelJars(), args);
  }

  /**
   * Runs the CLI as {@link #in(Path, Map, String...)} does, embedding with {@code embedders} and
   * reranking, when rerank is on, with {@code rerankers}.
   */
  public static CliRun in(
      Path home,
      Map<String, String> variables,
      EmbedderSource embedders,
      RerankerSource rerankers,
      String... args) {
    var env = new HashMap<>(variables);
    env.putIfAbsent("MEMORY_HOME", home.toString());
    var out = new ByteArrayOutputStream();
    var err = new ByteArrayOutputStream();
    int exit;
    try (var outStream = new PrintStream(out, true, StandardCharsets.UTF_8);
        var errStream = new PrintStream(err, true, StandardCharsets.UTF_8)) {
      exit =
          MemoryCli.run(
              new CliEnvironment(env, home, "jordan", outStream, errStream, embedders, rerankers),
              args);
    }
    return new CliRun(
        exit, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
  }

  /** Runs the CLI with no variables beyond {@code MEMORY_HOME}. */
  public static CliRun in(Path home, String... args) {
    return in(home, Map.of(), args);
  }

  /** Stdout parsed as one JSON document. */
  public JsonNode json() {
    return JSON.readTree(out);
  }

  /** Stderr parsed as one JSON document. */
  public JsonNode errorJson() {
    return JSON.readTree(err);
  }
}
