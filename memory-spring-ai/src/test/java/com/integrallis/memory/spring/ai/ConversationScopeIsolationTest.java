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
import com.integrallis.memory.facade.Memory;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * #577 in the Spring AI adapter: the capture advisor bound to a tenant and subject ({@code
 * integrallis.memory.tenant}/{@code subject}, or {@code conversationScoped(tenant, subject)}) read
 * a conversation id shaped {@code tenant/subject/session} as that scope, whatever tenant and
 * subject it named, so a request could write turns into another tenant's conversation. Driven
 * through a real {@code ChatClient} with the auto-configured advisor, as an application reaches it.
 */
class ConversationScopeIsolationTest {

  private static final Embedder EMBEDDER =
      new Embedder() {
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

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withConfiguration(AutoConfigurations.of(MemoryAutoConfiguration.class))
          .withBean(Embedder.class, () -> EMBEDDER)
          .withPropertyValues(
              "integrallis.memory.tenant=acme", "integrallis.memory.subject=jordan");

  private static final ChatModel MODEL =
      prompt -> new ChatResponse(List.of(new Generation(new AssistantMessage("ok"))));

  private static String ask(ChatClient client, String conversationId, String text) {
    return client
        .prompt()
        .user(text)
        .advisors(a -> a.param(ConversationCaptureAdvisor.CONVERSATION_ID, conversationId))
        .call()
        .content();
  }

  private static List<String> transcript(Memory memory, MemoryScope scope) {
    return memory
        .sessions()
        .get(scope, Instant.now())
        .map(s -> s.messages())
        .orElse(List.of())
        .stream()
        .map(m -> m.role() + " " + m.content())
        .toList();
  }

  @Test
  void theAutoConfiguredAdvisorRefusesAConversationIdOutsideItsTenantAndSubject() {
    runner.run(
        context -> {
          var memory = context.getBean(Memory.class);
          var client =
              ChatClient.builder(MODEL)
                  .defaultAdvisors(context.getBean(ConversationCaptureAdvisor.class))
                  .build();

          assertThatThrownBy(() -> ask(client, "globex/mallory/s1", "Injected."))
              .isInstanceOf(IllegalArgumentException.class)
              .hasMessageContaining("acme/jordan");
          assertThatThrownBy(() -> ask(client, "acme/kim/s1", "Injected."))
              .isInstanceOf(IllegalArgumentException.class);

          assertThat(transcript(memory, MemoryScope.of("globex", "mallory").withSession("s1")))
              .isEmpty();
          assertThat(transcript(memory, MemoryScope.of("acme", "kim").withSession("s1"))).isEmpty();
        });
  }

  @Test
  void aConversationIdNamingTheAdvisorsOwnTenantAndSubjectStillWorks() {
    runner.run(
        context -> {
          var memory = context.getBean(Memory.class);
          var client =
              ChatClient.builder(MODEL)
                  .defaultAdvisors(context.getBean(ConversationCaptureAdvisor.class))
                  .build();

          assertThat(ask(client, "acme/jordan/s1", "Full id.")).isEqualTo("ok");
          assertThat(ask(client, "s1", "Plain id.")).isEqualTo("ok");

          assertThat(transcript(memory, MemoryScope.of("acme", "jordan").withSession("s1")))
              .containsExactly("USER Full id.", "ASSISTANT ok", "USER Plain id.", "ASSISTANT ok");
        });
  }
}
