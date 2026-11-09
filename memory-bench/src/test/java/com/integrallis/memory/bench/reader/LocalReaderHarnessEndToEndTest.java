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

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.abort;

import com.integrallis.memory.inference.LocalChatModel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

/**
 * Plumbing, end to end: a real harness runner ({@code run_longmemeval.py --floor}) on a
 * two-question slice of LongMemEval-S, reading and judging through the local reader over a real
 * ModelJars model (Qwen3 0.6B q4_0), writes a result file whose {@code models} block records the
 * local route, the coordinate and the runtime. This is a smoke test of the route, not a
 * measurement: a 0.6B model judging its own floor answers produces no number worth reading, and
 * none is asserted.
 *
 * <p>Skips, naming why, unless all of these are present: the model's weights (ModelJars fetches
 * them on first open), a Python with the harness's dependencies ({@code MEMORY_BENCH_PYTHON}, else
 * {@code python3}), and the published LongMemEval-S file under {@code memory.bench.datasetCache}.
 */
class LocalReaderHarnessEndToEndTest {

  static final String COORDINATE =
      "org.modeljars.huggingface:ggml-org.qwen3-0.6b-gguf.q4_0:3.0.0-q4_0.1";

  @TempDir Path out;

  @Test
  void aRunnerOnATinySliceRecordsTheLocalRouteInItsResult() throws Exception {
    var harness = Path.of(System.getProperty("memory.bench.harnessDir", "harness"));
    var dataset =
        Path.of(System.getProperty("memory.bench.datasetCache", "."), "longmemeval-s.json");
    var python = System.getenv().getOrDefault("MEMORY_BENCH_PYTHON", "python3");
    if (!Files.isRegularFile(harness.resolve("run_longmemeval.py"))) {
      abort("harness not found at " + harness);
    }
    if (!Files.isRegularFile(dataset)) {
      abort("LongMemEval-S not found at " + dataset + " (published data, kept outside the repo)");
    }
    if (run(List.of(python, "-c", "import openai, tiktoken, nltk, datasets"), harness, Map.of())
        != 0) {
      abort(python + " lacks the harness's dependencies; set MEMORY_BENCH_PYTHON");
    }
    var previous = System.getProperty(LocalChatModel.MAX_CONTEXT_PROPERTY);
    System.setProperty(LocalChatModel.MAX_CONTEXT_PROPERTY, "4096");
    ModelJarsReader model;
    try {
      model = ModelJarsReader.open(COORDINATE);
    } catch (RuntimeException | Error e) {
      restore(previous);
      abort("local model unavailable, skipping: " + e);
      return;
    }
    try (model;
        var server = LocalReaderServer.start("127.0.0.1", 0, model, null, 256)) {
      var local = "local:" + COORDINATE;
      int status =
          run(
              List.of(
                  python,
                  "run_longmemeval.py",
                  "--floor",
                  "--reading",
                  "direct",
                  "--dataset",
                  dataset.toString(),
                  "--model",
                  local,
                  "--judge-model",
                  local,
                  "--max-questions",
                  "2",
                  "--run-tag",
                  "local-reader-e2e",
                  "--output-dir",
                  out.toString()),
              harness,
              Map.of("MEMORY_BENCH_LOCAL_BASE_URL", server.baseUrl().toString()));
      assertThat(status).as("runner exit status; its output is above").isZero();
    } finally {
      restore(previous);
    }

    Path result;
    try (var files = Files.list(out)) {
      result =
          files
              .filter(p -> p.getFileName().toString().startsWith("results_"))
              .findFirst()
              .orElseThrow(() -> new AssertionError("the runner wrote no result file"));
    }
    var root = (Map<?, ?>) new ObjectMapper().readValue(Files.readString(result), Object.class);
    var models = (Map<?, ?>) root.get("models");
    for (var dest : List.of("model", "judge_model")) {
      var entry = (Map<?, ?>) models.get(dest);
      assertThat(entry.get("route")).as(dest).isEqualTo("local");
      assertThat(entry.get("id")).as(dest).isEqualTo(COORDINATE);
      var served = (Map<?, ?>) entry.get("served");
      assertThat(served.get("coordinate")).as(dest).isEqualTo(COORDINATE);
      assertThat((String) served.get("runtime")).as(dest).startsWith("modeljars/");
      assertThat((String) served.get("modeljars_jar")).as(dest).startsWith("modeljars-");
    }
    // A local judge is a protocol deviation, and the result says so (#318).
    assertThat(((Map<?, ?>) root.get("judge_protocol")).get("matches")).isEqualTo(false);
    // The cost columns read the endpoint's usage counts.
    var cost = (Map<?, ?>) root.get("cost");
    assertThat(((Number) cost.get("reader_tokens_in_mean")).doubleValue()).isPositive();
  }

  private static void restore(String previous) {
    if (previous == null) {
      System.clearProperty(LocalChatModel.MAX_CONTEXT_PROPERTY);
    } else {
      System.setProperty(LocalChatModel.MAX_CONTEXT_PROPERTY, previous);
    }
  }

  private static int run(List<String> command, Path directory, Map<String, String> env)
      throws Exception {
    var builder =
        new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true);
    builder.environment().putAll(env);
    builder.environment().remove("MEMORY_BENCH_RESOLVE_ONLY");
    Process process;
    try {
      process = builder.start();
    } catch (java.io.IOException e) {
      return -1;
    }
    var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    if (!process.waitFor(15, TimeUnit.MINUTES)) {
      process.destroyForcibly();
      throw new AssertionError("runner did not finish in 15 minutes:\n" + output);
    }
    System.out.println(output);
    return process.exitValue();
  }
}
