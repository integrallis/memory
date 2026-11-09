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
package com.integrallis.memory.bench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.inference.ModelRef;
import com.integrallis.memory.server.StageModels;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * Every bench sweep picks its model through {@link BenchModels} under the server's rule (#201,
 * #255): with no setting it runs a local model, a hosted one is named with {@code openai:}, and a
 * bare hosted id is refused rather than guessed at.
 */
class BenchModelsTest {

  /** Each sweep's model setting, read as its {@code main} reads it, with the property unset. */
  private static Map<String, Function<String, ModelRef>> sweeps() {
    var sweeps = new LinkedHashMap<String, Function<String, ModelRef>>();
    sweeps.put("DatasetSweep", DatasetSweep::model);
    sweeps.put("DerivativeKeySweep", DerivativeKeySweep::model);
    sweeps.put("IndexRecallGate", IndexRecallGate::model);
    sweeps.put("PoisoningSweep", PoisoningSweep::model);
    sweeps.put("PredicateEquivalenceSweep", PredicateEquivalenceSweep::model);
    sweeps.put("PredicateStabilityProbe", PredicateStabilityProbe::model);
    sweeps.put("RecordSizeSweep", RecordSizeSweep::model);
    return sweeps;
  }

  @Test
  void everySweepRunsALocalModelWhenNoneIsNamed() {
    sweeps()
        .forEach(
            (sweep, model) ->
                assertThat(model.apply(null).local())
                    .as(sweep + " with memory.bench.model unset")
                    .isTrue());
  }

  @Test
  void everySweepRefusesABareHostedId() {
    sweeps()
        .forEach(
            (sweep, model) ->
                assertThatThrownBy(() -> model.apply("gpt-4o-mini-2024-07-18"))
                    .as(sweep)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("openai:gpt-4o-mini-2024-07-18"));
  }

  @Test
  void aSweepWithNoHostedImplementationRefusesAPrefixedHostedModel() {
    assertThatThrownBy(() -> RecordSizeSweep.model("openai:text-embedding-3-small"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("no hosted");
  }

  @Test
  void theHostedEmbedderIsReachedOnlyThroughThePrefix() {
    var hosted = DatasetSweep.model("openai:text-embedding-3-small");

    assertThat(hosted.hosted()).isTrue();
    assertThat(hosted.id()).isEqualTo("text-embedding-3-small");
  }

  @Test
  void shortNamesAndCoordinatesOpenTheSameCoordinateAsBefore() {
    // Embedding caches are keyed on the coordinate string, so resolving must not change it.
    var coordinate =
        "org.modeljars.huggingface:ggml-org.embeddinggemma-300m-gguf.q8_0:3.0.0-q8_0.1";

    assertThat(DatasetSweep.model("gemma-300m").id()).isEqualTo(coordinate);
    assertThat(DatasetSweep.model(coordinate).id()).isEqualTo(coordinate);
    assertThat(DatasetSweep.model("modeljars:" + coordinate).id()).isEqualTo(coordinate);
  }

  @Test
  void thePredicateProbeDefaultsToTheServersLocalExtractor() {
    var model = PredicateStabilityProbe.model(null);

    assertThat(model.configured()).isEqualTo(StageModels.DEFAULT_FACTS);
    assertThat(PredicateStabilityProbe.model("openai:gpt-4o-mini-2024-07-18").hosted()).isTrue();
  }

  @Test
  void anEmptySettingIsRefusedNotDefaulted() {
    assertThatThrownBy(() -> BenchModels.resolve("memory.bench.model", " ", Map.of()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("memory.bench.model");
  }
}
