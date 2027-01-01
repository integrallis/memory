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
package com.integrallis.memory.spring.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Reranker;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The retrieval switches through the Spring AI starter (#71, #289, #391): {@code
 * integrallis.memory.retrieval.*} reaches the auto-configured {@link Memory}, each property changes
 * what recall does, and a gate with nothing to gate stops the context. The reranker is the
 * application's own {@link Reranker} bean, used only when {@code integrallis.memory.rerank.enabled}
 * says so.
 */
class MemoryAutoConfigurationRetrievalTest {

  static final Principal WHO = Principal.user("default", "default");
  static final MemoryScope SCOPE = MemoryScope.of("default", "default");
  static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  // Semantic ranks A first, X second, B third; BM25 on "falcon" ranks B then A. RRF k=1 leads with
  // A, additive with B (the same fixture as memory-facade's RetrievalKnobsTest).
  static final String A =
      "Notes about the falcon and many other unrelated words written down today";
  static final String X = "Kestrel sighting near the river bank";
  static final String B = "falcon falcon falcon";
  static final String Z = "Owl at midnight";
  static final String WREN = "wren";
  static final String WHEN_WREN = "When did the wren arrive";

  static final Map<String, float[]> VECTORS =
      Map.of(
          "falcon",
          new float[] {1, 0, 0, 0},
          WREN,
          new float[] {0, 0.6f, 0, 0.8f},
          WHEN_WREN,
          new float[] {0, 0.6f, 0, 0.8f},
          A,
          new float[] {1, 0, 0, 0},
          X,
          new float[] {0.8f, 0.6f, 0, 0},
          B,
          new float[] {0.6f, 0, 0.8f, 0},
          Z,
          new float[] {0.1f, 0, 0, 0.995f});

  static final class Reversing implements Reranker {
    final AtomicInteger calls = new AtomicInteger();

    @Override
    public List<Integer> rerank(String query, List<String> documents) {
      calls.incrementAndGet();
      var order = new ArrayList<Integer>();
      for (var i = documents.size() - 1; i >= 0; i--) {
        order.add(i);
      }
      return order;
    }
  }

  @Configuration
  static class Fixture {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var known = VECTORS.get(text);
          if (known != null) {
            return known.clone();
          }
          var vector = new float[4];
          vector[Math.floorMod(text.hashCode(), 4)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 4;
        }
      };
    }

    @Bean
    Reversing reranker() {
      return new Reversing();
    }
  }

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withConfiguration(AutoConfigurations.of(MemoryAutoConfiguration.class))
          .withUserConfiguration(Fixture.class);

  private static void seed(Memory memory) {
    var id = 0;
    for (var text : List.of(A, X, B, Z)) {
      memory.remember(
          WHO,
          MemoryRecord.create(
              "m" + id++, SCOPE, "semantic", text, Map.of("authority", "AGENT"), T0));
    }
  }

  private static String top(Memory memory, String query) {
    return memory.recall(WHO, SCOPE, query, 1, MemoryFilter.any(), false).getFirst().content();
  }

  /** The auto-configured memory ranks without recency, the library default since #842. */
  @Test
  void theAutoConfiguredMemoryRanksWithoutRecency() {
    runner.run(
        context ->
            assertThat(context.getBean(Memory.class).engine().settings().describe())
                .contains(" recency=off "));
  }

  @Test
  void fusionChangesWhichMemoryLeads() {
    runner.run(
        context -> {
          var memory = context.getBean(Memory.class);
          seed(memory);
          assertThat(top(memory, "falcon")).isEqualTo(A);
        });
    runner
        .withPropertyValues("integrallis.memory.retrieval.fusion=additive")
        .run(
            context -> {
              var memory = context.getBean(Memory.class);
              assertThat(memory.engine().settings().describe()).contains("fusion=additive");
              seed(memory);
              assertThat(top(memory, "falcon")).isEqualTo(B);
            });
  }

  @Test
  void theDifficultyGateSkipsTheRerankerOnAConfidentQuery() {
    runner
        .withPropertyValues(
            "integrallis.memory.rerank.enabled=true",
            "integrallis.memory.retrieval.difficulty-gate=0.9")
        .run(
            context -> {
              var memory = context.getBean(Memory.class);
              seed(memory);
              top(memory, "falcon"); // best cosine 1.0
              top(memory, WREN); // best cosine 0.8
              assertThat(memory.engine().rerankSkippedByGate()).isEqualTo(1);
              assertThat(memory.engine().rerankRuns()).isEqualTo(1);
            });
    runner
        .withPropertyValues("integrallis.memory.rerank.enabled=true")
        .run(
            context -> {
              var memory = context.getBean(Memory.class);
              seed(memory);
              top(memory, "falcon");
              assertThat(memory.engine().rerankSkippedByGate()).isZero();
              assertThat(memory.engine().rerankRuns()).isEqualTo(1);
            });
  }

  @Test
  void theIntentGateSkipsTheRerankerOnATemporalQuery() {
    runner
        .withPropertyValues(
            "integrallis.memory.rerank.enabled=true",
            "integrallis.memory.retrieval.intent-gate=heuristic")
        .run(
            context -> {
              var memory = context.getBean(Memory.class);
              assertThat(memory.engine().intentClassifier()).isPresent();
              seed(memory);
              top(memory, WHEN_WREN);
              top(memory, WREN);
              assertThat(memory.engine().rerankSkippedByIntent()).isEqualTo(1);
              assertThat(memory.engine().rerankRuns()).isEqualTo(1);
            });
  }

  @Test
  void theRerankerBeanIsUsedOnlyWhenAsked() {
    runner.run(
        context -> {
          var memory = context.getBean(Memory.class);
          seed(memory);
          top(memory, "falcon");
          assertThat(context.getBean(Reversing.class).calls).hasValue(0);
          assertThat(memory.engine().rerankRuns()).isZero();
        });
  }

  @Test
  void aGateWithNothingToGateStopsTheContext() {
    refuses(
        "needs integrallis.memory.rerank.enabled=true",
        "integrallis.memory.retrieval.difficulty-gate=0.9");
    refuses(
        "integrallis.memory.retrieval.intent-gate=heuristic needs",
        "integrallis.memory.retrieval.intent-gate=heuristic");
    refuses("no model-backed intent classifier", "integrallis.memory.retrieval.intent-gate=model");
    refuses("expected rrf, additive or adaptive", "integrallis.memory.retrieval.fusion=borda");
    refuses(
        "must be in [0, 1]",
        "integrallis.memory.rerank.enabled=true",
        "integrallis.memory.retrieval.difficulty-gate=1.5");
  }

  @Test
  void rerankWithoutARerankerBeanStopsTheContext() {
    new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(MemoryAutoConfiguration.class))
        .withBean(Embedder.class, () -> new Fixture().embedder())
        .withPropertyValues("integrallis.memory.rerank.enabled=true")
        .run(
            context ->
                assertThat(context)
                    .getFailure()
                    .rootCause()
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("needs a com.integrallis.memory.api.inference.Reranker"));
  }

  /** The context fails, and the reason it gives is the one the property's rule states. */
  private void refuses(String message, String... properties) {
    runner
        .withPropertyValues(properties)
        .run(
            context ->
                assertThat(context)
                    .getFailure()
                    .rootCause()
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(message));
  }
}
