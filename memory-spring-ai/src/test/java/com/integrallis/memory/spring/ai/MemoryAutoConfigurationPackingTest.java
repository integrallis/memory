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
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The recall advisor's budget and packing strategy through the Spring AI starter (#73): {@code
 * integrallis.memory.recall.budget-tokens} and {@code integrallis.memory.recall.packing} reach the
 * auto-configured advisor, and each changes what it puts in front of the model. Unset, the advisor
 * injects every recalled memory whole, as before.
 */
class MemoryAutoConfigurationPackingTest {

  static final Principal WHO = Principal.user("default", "default");
  static final MemoryScope SCOPE = MemoryScope.of("default", "default");
  static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  static final List<String> BODIES =
      List.of(
          "Release checklist for the payments service\nStep one: freeze the branch. Step two: run"
              + " the migration dry run. Step three: page the on-call engineer.",
          "Jordan's travel preferences\nAisle seat, no red-eye flights, trains under four hours,"
              + " refundable fares for work trips.",
          "Office wifi password rotation\nThe guest password rotates on the first Monday of each"
              + " month.");

  @Configuration
  static class Fixture {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          // Each memory on its own axis, so admission sees three distinct memories; the question
          // sits between them, so recall returns all three.
          var i = BODIES.indexOf(text);
          if (i >= 0) {
            var vector = new float[4];
            vector[i] = 1;
            return vector;
          }
          return new float[] {0.577f, 0.577f, 0.577f, 0};
        }

        @Override
        public int dimension() {
          return 4;
        }
      };
    }
  }

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withConfiguration(AutoConfigurations.of(MemoryAutoConfiguration.class))
          .withUserConfiguration(Fixture.class)
          .withPropertyValues("integrallis.memory.recall.enabled=true");

  private static String injected(org.springframework.context.ApplicationContext context) {
    var memory = context.getBean(Memory.class);
    for (var i = 0; i < BODIES.size(); i++) {
      memory.remember(
          WHO,
          MemoryRecord.create(
              "m" + i, SCOPE, "semantic", BODIES.get(i), Map.of("authority", "AGENT"), T0));
    }
    var advisor = context.getBean(MemoryRecallAdvisor.class);
    var request =
        ChatClientRequest.builder()
            .prompt(new Prompt(new UserMessage("What should I remember?")))
            .build();
    return advisor.before(request, null).prompt().getInstructions().getFirst().getText();
  }

  @Test
  void unsetInjectsEveryRecalledMemoryWhole() {
    runner.run(
        context -> {
          var text = injected(context);
          assertThat(text).contains(BODIES.get(0), BODIES.get(1), BODIES.get(2));
          assertThat(text).doesNotContain("[context:");
        });
  }

  @Test
  void aBudgetTruncatesTheGreedyFillAndSaysSo() {
    runner
        .withPropertyValues("integrallis.memory.recall.budget-tokens=120")
        .run(
            context -> {
              var text = injected(context);
              assertThat(text).contains("/120 tokens, ");
              assertThat(BODIES.stream().filter(text::contains).count())
                  .as("whole memories that fit in 120 tokens beside the header")
                  .isBetween(1L, 2L);
            });
  }

  @Test
  void theInjectedTextIsWithinTheBudgetExactly() {
    // Owner decision 2026-12-06: separators and the footer count, so the injected text, measured
    // by the advisor's own estimator (four characters per token), never exceeds the budget.
    var estimator = new com.integrallis.memory.api.text.CharactersPerTokenEstimator();
    for (var packing : List.of("greedy", "index")) {
      runner
          .withPropertyValues(
              "integrallis.memory.recall.budget-tokens=120",
              "integrallis.memory.recall.packing=" + packing)
          .run(
              context -> {
                var text = injected(context);
                assertThat(estimator.estimateTokens(text)).as(packing).isLessThanOrEqualTo(120);
                assertThat(text)
                    .as(packing)
                    .contains(" " + estimator.estimateTokens(text) + "/120 tokens, ");
              });
    }
  }

  @Test
  void theIndexStrategyListsIdsAndFirstLinesInsteadOfBodies() {
    runner
        .withPropertyValues(
            "integrallis.memory.recall.budget-tokens=150",
            "integrallis.memory.recall.packing=index")
        .run(
            context -> {
              var text = injected(context);
              assertThat(text)
                  .contains("[m0] (semantic) Release checklist for the payments service")
                  .contains("[m1] (semantic) Jordan's travel preferences")
                  .contains("[m2] (semantic) Office wifi password rotation")
                  .contains("3 of 3 memories listed")
                  .doesNotContain("Step one")
                  .doesNotContain("Aisle seat");
            });
  }

  @Test
  void anUnknownStrategyStopsTheContext() {
    runner
        .withPropertyValues("integrallis.memory.recall.packing=bogus")
        .run(context -> assertThat(context).hasFailed());
  }
}
