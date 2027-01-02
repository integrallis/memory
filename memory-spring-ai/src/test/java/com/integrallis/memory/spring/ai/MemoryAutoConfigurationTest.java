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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** What adding the dependency does, and — as importantly — what it declines to do on its own. */
class MemoryAutoConfigurationTest {

  @Configuration
  static class WithEmbedder {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[8];
          vector[Math.floorMod(text.hashCode(), 8)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };
    }
  }

  @Configuration
  static class WithOwnMemory {
    @Bean
    Embedder embedder() {
      return new WithEmbedder().embedder();
    }

    @Bean
    Memory memory(Embedder embedder) {
      return Memory.builder().embedder(embedder).build();
    }
  }

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withConfiguration(AutoConfigurations.of(MemoryAutoConfiguration.class));

  @Configuration
  static class WithErasureCustomizer {
    static final java.util.List<String> ERASED = new java.util.concurrent.CopyOnWriteArrayList<>();

    @Bean
    MemoryBuilderCustomizer erasureRecorder() {
      return builder ->
          builder.erasureStep(
              certificate -> {
                ERASED.add(certificate.segment().segmentKey());
                return 0;
              });
    }
  }

  @Test
  void aBuilderCustomizerBeanIsAppliedBeforeTheMemoryIsBuilt() {
    // How memory-spring-ai-session puts its session-log erasure step on the builder (#445 review).
    runner
        .withUserConfiguration(WithEmbedder.class, WithErasureCustomizer.class)
        .run(
            context -> {
              var memory = context.getBean(Memory.class);
              var segment = com.integrallis.memory.api.model.MemoryScope.of("acme", "jordan");
              memory.erase(
                  com.integrallis.memory.api.security.Principal.user("jordan", "acme"),
                  segment,
                  "req-1");
              assertThat(WithErasureCustomizer.ERASED).contains(segment.segmentKey());
            });
  }

  @Test
  void anEmbedderIsEnoughToGetAWorkingMemorySystem() {
    runner
        .withUserConfiguration(WithEmbedder.class)
        .run(
            context -> {
              assertThat(context).hasSingleBean(Memory.class);
              assertThat(context).hasSingleBean(ConversationCaptureAdvisor.class);
              // History is not taken over: no ChatMemory bean, so Spring AI's own short-term
              // mechanism is neither replaced nor suppressed by this configuration. Spring AI
              // 2.1.0 marks ChatMemory @Deprecated(since = "2.1.0", forRemoval = true), which a
              // class literal turns into a -Werror failure on that line, so it is named instead:
              // the same assertion then compiles on every supported line (#48).
              assertThat(context)
                  .doesNotHaveBean(Class.forName("org.springframework.ai.chat.memory.ChatMemory"));
            });
  }

  @Test
  void withoutAnEmbedderNothingIsConfiguredRatherThanFailing() {
    // The embedder is the one argument the facade cannot default. An application that has not
    // supplied one should start and say nothing was configured, not crash at context refresh.
    runner.run(
        context -> {
          assertThat(context).hasNotFailed();
          assertThat(context).doesNotHaveBean(Memory.class);
        });
  }

  @Test
  void theRecallAdvisorIsOptIn() {
    // An advisor rewriting every prompt is a surprise; an application asks for it.
    runner
        .withUserConfiguration(WithEmbedder.class)
        .run(context -> assertThat(context).doesNotHaveBean(MemoryRecallAdvisor.class));

    runner
        .withUserConfiguration(WithEmbedder.class)
        .withPropertyValues("integrallis.memory.recall.enabled=true")
        .run(context -> assertThat(context).hasSingleBean(MemoryRecallAdvisor.class));
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void captureWrapsARecallFailureRegardlessOfRegistrationOrder(boolean beans) {
    var unavailable = new IllegalStateException("embedding unavailable");
    Embedder embedder =
        new Embedder() {
          @Override
          public float[] embed(String text) {
            throw unavailable;
          }

          @Override
          public int dimension() {
            return 1;
          }
        };
    runner
        .withBean(Embedder.class, () -> embedder)
        .withPropertyValues("integrallis.memory.recall.enabled=true")
        .run(
            context -> {
              var memory = context.getBean(Memory.class);
              var scope = MemoryScope.of("default", "default").withSession("demo");
              var capture =
                  beans
                      ? context.getBean(ConversationCaptureAdvisor.class)
                      : ConversationCaptureAdvisor.builder()
                          .sessions(memory.sessions())
                          .conversationScoped("default", "default")
                          .build();
              var recall =
                  beans
                      ? context.getBean(MemoryRecallAdvisor.class)
                      : MemoryRecallAdvisor.builder()
                          .store(memory.secured())
                          .embedder(embedder)
                          .actingAs(Principal.user("default", "default"), scope.segment())
                          .build();
              ChatModel model =
                  prompt -> {
                    throw new AssertionError("recall should fail before the model");
                  };
              var client = ChatClient.builder(model).defaultAdvisors(recall, capture).build();
              assertThatThrownBy(
                      () ->
                          client
                              .prompt()
                              .user("Which game?")
                              .advisors(
                                  a -> a.param(ConversationCaptureAdvisor.CONVERSATION_ID, "demo"))
                              .call()
                              .content())
                  .isSameAs(unavailable);
              var transcript = memory.sessions().get(scope, Instant.now()).orElseThrow();
              assertThat(transcript.messages())
                  .singleElement()
                  .satisfies(
                      message -> {
                        assertThat(message.content()).isEqualTo("Which game?");
                        assertThat(message.isFailed()).isTrue();
                      });
              assertThat(transcript.contextMessages()).isEmpty();
            });
  }

  @Test
  void anApplicationThatBuildsItsOwnMemoryKeepsIt() {
    // Someone with their own stores, evaluator or PII policy must not have it replaced.
    runner
        .withUserConfiguration(WithOwnMemory.class)
        .run(
            context -> {
              // Exactly one Memory, and it is the application's own bean definition — the
              // auto-configuration stepped aside rather than adding a second.
              assertThat(context).hasSingleBean(Memory.class);
              assertThat(context.getBeanFactory().getBeanDefinition("memory").getFactoryBeanName())
                  .contains("WithOwnMemory");
            });
  }

  @Test
  void theWholeConfigurationCanBeSwitchedOff() {
    runner
        .withUserConfiguration(WithEmbedder.class)
        .withPropertyValues("integrallis.memory.enabled=false")
        .run(context -> assertThat(context).doesNotHaveBean(Memory.class));
  }

  @Test
  void memoriesPersistWhenADataDirectoryIsConfigured(@TempDir java.nio.file.Path directory) {
    runner
        .withUserConfiguration(WithEmbedder.class)
        .withPropertyValues("integrallis.memory.data-dir=" + directory)
        .run(
            context -> {
              var memory = context.getBean(Memory.class);
              memory.remember(
                  com.integrallis.memory.api.security.Principal.user("default", "default"),
                  com.integrallis.memory.api.model.MemoryRecord.create(
                      "m1",
                      com.integrallis.memory.api.model.MemoryScope.of("default", "default"),
                      "semantic",
                      "Persisted through auto-configuration.",
                      java.util.Map.of("authority", "AGENT"),
                      java.time.Instant.now()));
            });

    // A second context over the same directory sees what the first wrote, re-indexed.
    runner
        .withUserConfiguration(WithEmbedder.class)
        .withPropertyValues("integrallis.memory.data-dir=" + directory)
        .run(
            context -> {
              var memory = context.getBean(Memory.class);
              assertThat(
                      memory.recall(
                          com.integrallis.memory.api.security.Principal.user("default", "default"),
                          com.integrallis.memory.api.model.MemoryScope.of("default", "default"),
                          "Persisted through auto-configuration.",
                          3))
                  .isNotEmpty();
            });
  }
}
