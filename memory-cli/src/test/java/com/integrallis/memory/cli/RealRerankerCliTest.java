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

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #468 with the shipped reranker: {@code --rerank} through the embedded backend fetches, verifies
 * and loads the MS MARCO MiniLM-L6 cross-encoder from its ModelJars marker on first use, and recall
 * puts the passage that answers the question first. Opt-in, as every real-model test here: it runs
 * only with {@code -Pcli.realReranker=true} ({@code ./gradlew :memory-cli:test
 * -Pcli.realReranker=true --tests '*RealRerankerCliTest'}), because the first run downloads the
 * weights. The embedder stays the stub, so only the reranker's model is loaded.
 */
class RealRerankerCliTest {

  static final String ENABLED = "memory.cli.realReranker";

  @TempDir Path home;

  @Test
  void theShippedCrossEncoderRanksTheAnsweringPassageFirst() {
    assumeTrue(Boolean.getBoolean(ENABLED), "opt-in: -Pcli.realReranker=true");
    var source = RerankerSource.modelJars();
    for (var text :
        List.of(
            "The cafe on Main Street opens at nine in the morning.",
            "Main Street was repaved last summer.",
            "The library on Main Street closes at six.")) {
      var run = CliRun.in(home, Map.of(), CliRun.STUB_EMBEDDER, source, "remember", text);
      assertThat(run.exit()).as(run.err()).isZero();
    }
    var run =
        CliRun.in(
            home,
            Map.of(),
            CliRun.STUB_EMBEDDER,
            source,
            "--rerank",
            "recall",
            "When does the cafe on Main Street open?",
            "-k",
            "3",
            "-o",
            "json");
    assertThat(run.exit()).as(run.err()).isZero();
    var contents = new ArrayList<String>();
    run.json().get("items").forEach(item -> contents.add(item.get("content").asString()));
    assertThat(contents.getFirst()).contains("opens at nine");

    var config =
        CliRun.in(home, Map.of(), CliRun.STUB_EMBEDDER, source, "--rerank", "config", "-o", "json")
            .json();
    assertThat(config.get("backend").get("reported").get("rerankModel").asString())
        .isEqualTo("modeljars:" + RerankerSource.DEFAULT_COORDINATE);
  }
}
