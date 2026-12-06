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
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.spring.ai.MemoryAutoConfiguration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.model.session.autoconfigure.SessionServiceAutoConfiguration;
import org.springframework.ai.session.CreateSessionRequest;
import org.springframework.ai.session.SessionAttributes;
import org.springframework.ai.session.SessionService;
import org.springframework.ai.session.compaction.WindowCompactionStrategy;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * #445: the forwarding is a bean an application wraps its compaction strategy with, wired to the
 * {@code Memory} bean's working memory and the session repository's tenant.
 */
class CompactionForwardingAutoConfigurationTest {

  @Configuration
  static class WithEmbedder {
    @Bean
    Embedder embedder() {
      return SessionFixtures.wordEmbedder();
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
          .withPropertyValues(
              "integrallis.memory.session.enabled=true",
              "integrallis.memory.tenant=acme",
              "integrallis.memory.subject=guest");

  @Test
  void theForwardingBeanWrapsAStrategySoCompactionReachesTheMemoryBeansWorkingMemory() {
    runner.run(
        context -> {
          assertThat(context).hasNotFailed();
          var forwarding = context.getBean(CompactionForwarding.class);
          var service = context.getBean(SessionService.class);
          var memory = context.getBean(Memory.class);
          service.create(
              CreateSessionRequest.builder()
                  .id("chat-1")
                  .metadata(SessionAttributes.PRINCIPAL_NAME, "jordan")
                  .build());
          service.create(CreateSessionRequest.builder().id("chat-2").build());
          for (var id : java.util.List.of("chat-1", "chat-2")) {
            service.appendMessage(id, new UserMessage("first"));
            service.appendMessage(id, new UserMessage("second"));
            service.compact(
                id,
                request -> true,
                forwarding.wrap(WindowCompactionStrategy.builder().lastTurns(1).build()));
          }

          assertThat(
                  memory
                      .sessions()
                      .get(MemoryScope.of("acme", "jordan").withSession("chat-1"), Instant.now())
                      .orElseThrow()
                      .messages())
              .extracting(MemoryMessage::content)
              .containsExactly("first");
          // A session that names no principal is forwarded under integrallis.memory.subject.
          assertThat(
                  memory
                      .sessions()
                      .get(MemoryScope.of("acme", "guest").withSession("chat-2"), Instant.now())
                      .orElseThrow()
                      .messages())
              .extracting(MemoryMessage::content)
              .containsExactly("first");
        });
  }

  @Test
  void withoutAMemoryThereIsNothingToForwardTo() {
    new ApplicationContextRunner()
        .withConfiguration(
            AutoConfigurations.of(
                MemoryAutoConfiguration.class,
                MemorySessionAutoConfiguration.class,
                SessionServiceAutoConfiguration.class))
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context).doesNotHaveBean(CompactionForwarding.class);
            });
  }
}
