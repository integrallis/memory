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
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.session.DefaultSessionService;
import org.springframework.ai.session.InMemorySessionRepository;
import org.springframework.ai.session.advisor.SessionAdvisors;
import org.springframework.ai.tool.annotation.Tool;

class SessionRecipeTest {
  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan").withSession("demo");

  static ChatResponse answer(String text) {
    return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
  }

  static class GameTools {
    @Tool(description = "Returns the favorite game")
    public String favoriteGame() {
      return "Ticket to Ride";
    }
  }

  @Test
  void twoTurnArticleRecipeKeepsHistoryAndCapturesEachExchangeOnce() {
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(1),
            null,
            RetrievalSettings.defaults().semanticOnly())) {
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
      var prompts = new ArrayList<Prompt>();
      ChatModel model =
          prompt -> {
            prompts.add(prompt);
            return answer("Noted.");
          };
      var client =
          ChatClient.builder(model)
              .defaultAdvisors(SessionAdvisors.builder(spring).build())
              .defaultAdvisors(capture)
              .build();
      client
          .prompt()
          .user("My favorite game is Ticket to Ride.")
          .advisors(SessionAdvisors.session("demo"))
          .call()
          .content();
      client
          .prompt()
          .user("Which game?")
          .advisors(SessionAdvisors.session("demo"))
          .call()
          .content();
      assertThat(prompts.get(1).getInstructions()).hasSize(3);
      assertThat(spring.getActiveMessages("demo")).hasSize(4);
      assertThat(working.get(SCOPE, Instant.now()).orElseThrow().messages()).hasSize(4);
      client
          .prompt()
          .user("Which game?")
          .advisors(SessionAdvisors.session("new-chat"))
          .call()
          .content();
      assertThat(prompts.get(2).getInstructions()).hasSize(1);
    }
  }

  @Test
  void aToolLoopMustCaptureOneQuestionAndOnlyItsFinalAnswer() {
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(1),
            null,
            RetrievalSettings.defaults().semanticOnly())) {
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
      var calls = new AtomicInteger();
      ChatModel model =
          new ChatModel() {
            @Override
            public ChatOptions getOptions() {
              return ToolCallingChatOptions.builder().build();
            }

            @Override
            public ChatResponse call(Prompt prompt) {
              if (calls.getAndIncrement() == 0) {
                var message =
                    AssistantMessage.builder()
                        .content("")
                        .toolCalls(
                            List.of(
                                new AssistantMessage.ToolCall(
                                    "call-1", "function", "favoriteGame", "{}")))
                        .build();
                return new ChatResponse(List.of(new Generation(message)));
              }
              return answer("Your favorite is Ticket to Ride.");
            }
          };
      var client =
          ChatClient.builder(model)
              .defaultOptions(ToolCallingChatOptions.builder())
              .defaultTools(new GameTools())
              .defaultAdvisors(SessionAdvisors.builder(spring).build())
              .defaultAdvisors(capture)
              .build();
      assertThat(
              client
                  .prompt()
                  .user("Which game?")
                  .advisors(SessionAdvisors.session("demo"))
                  .call()
                  .content())
          .isEqualTo("Your favorite is Ticket to Ride.");
      assertThat(calls.get()).isEqualTo(2);
      assertThat(working.get(SCOPE, Instant.now()).orElseThrow().messages())
          .extracting(MemoryMessage::content)
          .containsExactly("Which game?", "Your favorite is Ticket to Ride.");
    }
  }

  @Test
  void aNewSessionRecallsLongTermFactsWithoutCapturingThemAsNewUserStatements() {
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(1),
            null,
            RetrievalSettings.defaults().semanticOnly())) {
      store.remember(
          MemoryRecord.create(
              "favorite-game",
              SCOPE.segment(),
              MemoryType.SEMANTIC,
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
          prompt -> {
            prompts.add(prompt);
            return answer("Ticket to Ride.");
          };
      var client =
          ChatClient.builder(model)
              .defaultAdvisors(capture, recall)
              .defaultAdvisors(SessionAdvisors.builder(spring).build())
              .build();
      client
          .prompt()
          .user("Which board game do I like?")
          .advisors(SessionAdvisors.session("demo"))
          .call()
          .content();
      assertThat(prompts.getFirst().getInstructions().stream().map(m -> m.getText()).toList())
          .anyMatch(text -> text.contains("Jordan's favorite board game is Ticket to Ride."));
      assertThat(working.get(SCOPE, Instant.now()).orElseThrow().messages())
          .extracting(MemoryMessage::content)
          .containsExactly("Which board game do I like?", "Ticket to Ride.");
      assertThat(spring.getActiveMessages("demo")).hasSize(2);
    }
  }
}
