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
package com.integrallis.memory.spring.ai.session;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.ai.session.compaction.CompactionSummarizer;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class LocalSessionSummarizerAutoConfigurationTest {
  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withConfiguration(AutoConfigurations.of(LocalSessionSummarizerAutoConfiguration.class));

  @Test
  void explicitSessionAndSummarizerOptInRegistersALazyLocalBean() {
    enabled()
        .withPropertyValues(
            "integrallis.memory.session.summarizer.model=modeljars:fixture:missing:1")
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context).hasSingleBean(CompactionSummarizer.class);
              assertThat(context.getBean(CompactionSummarizer.class))
                  .isInstanceOf(LocalSessionSummarizer.class);
            }); // nonexistent marker proves neither construction nor close opens a model
  }

  @Test
  void optOutAndApplicationOverridesDoNotOpenOrRequireAModel() {
    runner.run(context -> assertThat(context).doesNotHaveBean(CompactionSummarizer.class));
    enabled()
        .withPropertyValues("integrallis.memory.enabled=false")
        .run(context -> assertThat(context).doesNotHaveBean(CompactionSummarizer.class));
    enabled()
        .withPropertyValues("integrallis.memory.session.enabled=false")
        .run(context -> assertThat(context).doesNotHaveBean(CompactionSummarizer.class));
    enabled()
        .withPropertyValues("integrallis.memory.session.summarizer.enabled=false")
        .run(context -> assertThat(context).doesNotHaveBean(CompactionSummarizer.class));
    CompactionSummarizer custom = request -> List.of();
    enabled()
        .withBean(CompactionSummarizer.class, () -> custom)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context.getBean(CompactionSummarizer.class)).isSameAs(custom);
            });
  }

  @Test
  void missingOrHostedModelsAndInvalidOutputBoundsAreConfigurationErrors() {
    enabled().run(context -> assertThat(context).hasFailed());
    enabled()
        .withPropertyValues("integrallis.memory.session.summarizer.model=gpt-anything")
        .run(context -> assertThat(context).hasFailed());
    for (var cap : List.of("0", "4097", "invalid")) {
      enabled()
          .withPropertyValues(
              "integrallis.memory.session.summarizer.model=modeljars:fixture:missing:1",
              "integrallis.memory.session.summarizer.max-tokens=" + cap)
          .run(context -> assertThat(context).hasFailed());
    }
  }

  private ApplicationContextRunner enabled() {
    return runner.withPropertyValues(
        "integrallis.memory.session.enabled=true",
        "integrallis.memory.session.summarizer.enabled=true");
  }
}
