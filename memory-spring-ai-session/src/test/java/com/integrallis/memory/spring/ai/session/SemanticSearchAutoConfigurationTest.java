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

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.spring.ai.MemoryAutoConfiguration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.model.session.autoconfigure.SessionServiceAutoConfiguration;
import org.springframework.ai.session.CreateSessionRequest;
import org.springframework.ai.session.EventQuery;
import org.springframework.ai.session.SessionRepository;
import org.springframework.ai.session.SessionService;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * #443: semantic search is off unless asked for (its recall gain depends on the query), and when
 * asked for the session service Spring AI builds answers {@code searchEvents} through it.
 */
class SemanticSearchAutoConfigurationTest {

  @Configuration
  static class WithEmbedder {
    @Bean
    Embedder embedder() {
      return SemanticSearchSessionRepositoryTest.conceptEmbedder();
    }
  }

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withConfiguration(
              AutoConfigurations.of(
                  MemoryAutoConfiguration.class,
                  MemorySessionAutoConfiguration.class,
                  SessionServiceAutoConfiguration.class))
          .withUserConfiguration(WithEmbedder.class)
          .withPropertyValues("integrallis.memory.session.enabled=true");

  private static void converse(SessionService service) {
    service.create(CreateSessionRequest.builder().id("chat-1").build());
    service.appendMessage("chat-1", new UserMessage("Where is my invoice?"));
    service.appendMessage("chat-1", new UserMessage("The bill has not arrived."));
  }

  @Test
  void offByDefaultSoSearchIsSpringAisKeywordReference() {
    runner.run(
        context -> {
          assertThat(context).hasNotFailed();
          assertThat(context).doesNotHaveBean(SemanticSearchSessionRepository.class);
          var service = context.getBean(SessionService.class);
          converse(service);
          assertThat(service.searchEvents("chat-1", EventQuery.keyword("invoice")))
              .extracting(e -> e.getMessage().getText())
              .containsExactly("Where is my invoice?");
        });
  }

  @Test
  void whenEnabledTheSessionServiceSearchesThroughIt() {
    runner
        .withPropertyValues(
            "integrallis.memory.session.semantic-search.enabled=true",
            "integrallis.memory.session.semantic-search.min-similarity=0.5")
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context.getBean(SessionRepository.class))
                  .isInstanceOf(SemanticSearchSessionRepository.class);
              var service = context.getBean(SessionService.class);
              converse(service);
              assertThat(service.searchEvents("chat-1", EventQuery.keyword("invoice")))
                  .extracting(e -> e.getMessage().getText())
                  .containsExactly("Where is my invoice?", "The bill has not arrived.");
            });
  }

  @Test
  void enablingItWithoutChoosingTheSimilarityFloorStopsTheContext() {
    runner
        .withPropertyValues("integrallis.memory.session.semantic-search.enabled=true")
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(context.getStartupFailure())
                  .rootCause()
                  .hasMessageContaining(
                      "integrallis.memory.session.semantic-search.min-similarity");
            });
  }

  @Test
  void enablingItWithoutAnEmbedderStopsTheContext() {
    new ApplicationContextRunner()
        .withConfiguration(
            AutoConfigurations.of(
                MemoryAutoConfiguration.class,
                MemorySessionAutoConfiguration.class,
                SessionServiceAutoConfiguration.class))
        .withPropertyValues(
            Map.of(
                    "integrallis.memory.session.enabled", "true",
                    "integrallis.memory.session.semantic-search.enabled", "true",
                    "integrallis.memory.session.semantic-search.min-similarity", "0.5")
                .entrySet()
                .stream()
                .map(e -> e.getKey() + "=" + e.getValue())
                .toArray(String[]::new))
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(context.getStartupFailure()).rootCause().hasMessageContaining("Embedder");
            });
  }
}
