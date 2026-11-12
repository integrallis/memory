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

import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.WorkingMemorySessions;
import com.integrallis.memory.security.SecuredMemoryStore;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.session.DefaultSessionService;
import org.springframework.ai.session.InMemorySessionRepository;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.advisor.SessionAdvisors;
import org.springframework.ai.session.compaction.CompactionRequest;
import org.springframework.ai.session.compaction.CompactionResult;
import org.springframework.ai.session.compaction.CompactionStrategy;

/**
 * Issue #43: long-term memory beside Spring AI Session's event-sourced history.
 *
 * <p>Session owns the short-term conversation; our advisors own the long-term layer. This test
 * verifies that the two layers do not interfere and that a Session compaction hook can forward
 * compacted turns into working memory through the {@link CompactionStrategy} SPI.
 */
class SessionBackedMemoryTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final String CHAT = "chat-0";

  @Test
  void recallBlockSitsAfterSessionHistoryAndCaptureSeesOneUserTurn() {
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(1),
            null,
            RetrievalSettings.defaults().semanticOnly())) {
      store.remember(
          MemoryRecord.create(
              "fave",
              SCOPE.segment(),
              MemoryType.EPISODIC,
              "Jordan's favorite board game is Ticket to Ride.",
              java.util.Map.of("authority", "HUMAN"),
              Instant.now()),
          new float[] {1});
      var working = new WorkingMemorySessions(new InMemoryDocumentStore(), store);
      var spring =
          DefaultSessionService.builder()
              .sessionRepository(InMemorySessionRepository.builder().build())
              .build();
      var capture =
          ConversationCaptureAdvisor.builder()
              .sessions(working)
              .scopes(ConversationCaptureAdvisor.conversationScoped("acme", "jordan"))
              .build();
      var recall =
          MemoryRecallAdvisor.builder()
              .store(SecuredMemoryStore.withDefaults(store))
              .principals(request -> Principal.user("jordan", "acme"))
              .scopes(request -> SCOPE.segment())
              .embedder(text -> new float[] {1})
              .build();
      var prompts = new ArrayList<Prompt>();
      ChatModel model =
          new ChatModel() {
            @Override
            public ChatOptions getOptions() {
              return ToolCallingChatOptions.builder().build();
            }

            ChatResponse answer(String text) {
              return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
            }

            @Override
            public ChatResponse call(Prompt prompt) {
              prompts.add(prompt);
              return answer("Ack.");
            }
          };
      var client =
          ChatClient.builder(model)
              .defaultSystem("You are a helpful assistant.")
              .defaultAdvisors(SessionAdvisors.builder(spring).build())
              .defaultAdvisors(capture, recall)
              .build();

      // First exchange establishes Session history
      client.prompt().user("Hello.").advisors(SessionAdvisors.session(CHAT)).call().content();
      // Second exchange: Session injects history + recall injects long-term memory
      client
          .prompt()
          .user("What do I like?")
          .advisors(SessionAdvisors.session(CHAT))
          .call()
          .content();

      assertThat(prompts).hasSize(2);
      var lastPrompt = prompts.get(1);
      var instructions = lastPrompt.getInstructions();
      // System message first: original system text + recall block appended
      assertThat(instructions.get(0)).isInstanceOf(SystemMessage.class);
      assertThat(instructions.get(0).getText())
          .startsWith("You are a helpful assistant.")
          .contains("Jordan's favorite board game is Ticket to Ride.");
      // After the system message comes Session's injected history (user then assistant from turn 1)
      assertThat(instructions.get(1))
          .isInstanceOf(UserMessage.class)
          .satisfies(m -> assertThat(m.getText()).isEqualTo("Hello."));
      assertThat(instructions.get(2))
          .isInstanceOf(AssistantMessage.class)
          .satisfies(m -> assertThat(m.getText()).isEqualTo("Ack."));
      // Then the current user question
      assertThat(instructions.get(3))
          .isInstanceOf(UserMessage.class)
          .satisfies(m -> assertThat(m.getText()).isEqualTo("What do I like?"));

      // Capture recorded exactly one user turn for the second exchange
      var transcript = working.get(SCOPE.withSession(CHAT), Instant.now()).orElseThrow();
      assertThat(transcript.messages())
          .extracting(MemoryMessage::content)
          .containsExactly("Hello.", "Ack.", "What do I like?", "Ack.");
    }
  }

  @Test
  void forwarderDeliversCoveredEventsAsMemoryMessages() {
    var forwarded = new java.util.ArrayList<MemoryMessage>();

    // A strategy that covers two events and emits a summary
    CompactionStrategy stub =
        request -> {
          var summary = new AssistantMessage("Summary.");
          return new CompactionResult(
              request.events(), List.of(), List.of(), List.of(summary), 0, "test");
        };

    var forwarder = new ForwardingCompactionStrategy(stub, forwarded::addAll);

    var events =
        List.of(
            SessionEvent.builder()
                .sessionId("s1")
                .type(org.springframework.ai.session.EventType.MESSAGE)
                .message(new UserMessage("Turn 0"))
                .build(),
            SessionEvent.builder()
                .sessionId("s1")
                .type(org.springframework.ai.session.EventType.MESSAGE)
                .message(new AssistantMessage("Answer 0"))
                .build());

    forwarder.compact(new CompactionRequest(null, events, events.size()));

    assertThat(forwarded).hasSize(2);
    assertThat(forwarded.get(0).content()).isEqualTo("Turn 0");
    assertThat(forwarded.get(0).role()).isEqualTo(MemoryMessage.Role.USER);
    assertThat(forwarded.get(1).content()).isEqualTo("Answer 0");
    assertThat(forwarded.get(1).role()).isEqualTo(MemoryMessage.Role.ASSISTANT);
  }

  @Test
  void forwarderDoesNotDeliverWhenCoveredEventsAreEmpty() {
    var forwarded = new java.util.ArrayList<MemoryMessage>();

    CompactionStrategy unchanged = request -> CompactionResult.unchanged();

    var forwarder = new ForwardingCompactionStrategy(unchanged, forwarded::addAll);

    forwarder.compact(new CompactionRequest(null, List.of(), 0));

    assertThat(forwarded).isEmpty();
  }
}
