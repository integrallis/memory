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

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.WorkingMemorySessions;
import com.integrallis.memory.security.SecuredMemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;

/**
 * What a Spring AI application gets from this library: its own {@code ChatMemory} contract over
 * working memory, and an advisor that puts recalled long-term memories in front of the model — both
 * honouring the access rules the rest of the system enforces.
 */
class SpringAiAdaptersTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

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

  private final MemoryStore engine =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(8),
          new Bm25TextIndex(),
          RetrievalSettings.defaults());
  private final SecuredMemoryStore secured = SecuredMemoryStore.withDefaults(engine);
  private final WorkingMemorySessions sessions =
      new WorkingMemorySessions(new InMemoryDocumentStore(), engine);

  @AfterEach
  void tearDown() {
    engine.close();
  }

  private ChatClientRequest requestSaying(String text) {
    return ChatClientRequest.builder().prompt(new Prompt(List.of(new UserMessage(text)))).build();
  }

  // --- ChatMemory ----------------------------------------------------------

  @Test
  void chatMemoryRoundTripsAConversationThroughWorkingMemory() {
    var memory = new MemoryChatMemory(sessions, MemoryChatMemory.defaultScopes("acme", "jordan"));

    memory.add("chat-1", List.of(new UserMessage("I moved to Lisbon.")));
    memory.add("chat-1", List.of(new AssistantMessage("Noted.")));

    var messages = memory.get("chat-1");
    assertThat(messages).hasSize(2);
    assertThat(messages.get(0).getMessageType()).isEqualTo(MessageType.USER);
    assertThat(messages.get(0).getText()).isEqualTo("I moved to Lisbon.");
    assertThat(messages.get(1).getMessageType()).isEqualTo(MessageType.ASSISTANT);

    memory.clear("chat-1");
    assertThat(memory.get("chat-1")).isEmpty();
  }

  @Test
  void conversationsAreScopedNotGlobal() {
    var memory = new MemoryChatMemory(sessions, MemoryChatMemory.defaultScopes("acme", "jordan"));

    // The explicit form addresses a tenant and subject directly — multi-tenancy is structural
    // here, so two tenants using the same conversation id must not collide.
    memory.add("acme/jordan/s1", List.of(new UserMessage("Jordan's turn.")));
    memory.add("globex/kim/s1", List.of(new UserMessage("Kim's turn.")));

    assertThat(memory.get("acme/jordan/s1"))
        .singleElement()
        .extracting(Message::getText)
        .isEqualTo("Jordan's turn.");
    assertThat(memory.get("globex/kim/s1"))
        .singleElement()
        .extracting(Message::getText)
        .isEqualTo("Kim's turn.");
  }

  @Test
  void aConversationStoredThroughSpringAiIsPromotableLikeAnyOtherSession() {
    var memory = new MemoryChatMemory(sessions, MemoryChatMemory.defaultScopes("acme", "jordan"));
    memory.add("acme/jordan/s1", List.of(new UserMessage("I prefer window seats.")));

    // The payoff over a plain message list: this is the working-memory tier, so it can be
    // extracted and promoted into long-term memory through admission.
    var session = MemoryScope.of("acme", "jordan").withSession("s1");
    var staged =
        sessions.extractAndStage(
            session,
            (messages, now) ->
                messages.stream()
                    .map(
                        m ->
                            com.integrallis.memory.api.extraction.ExtractedMemory.semantic(
                                m.content()))
                    .toList(),
            T0);
    assertThat(staged).hasSize(1);

    var promoted =
        sessions.promote(
            session, EMBEDDER, AdmissionSettings.defaults(), MemoryGovernor.none(), T0, true);
    assertThat(promoted.admitted()).isEqualTo(1);
  }

  // --- Advisor -------------------------------------------------------------

  private void remember(String id, String content) {
    engine.admit(
        MemoryRecord.create(id, JORDAN, MemoryType.SEMANTIC, content, Map.of(), T0),
        EMBEDDER.embed(content),
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T0);
  }

  @Test
  void theAdvisorPutsRecalledMemoriesInFrontOfTheModel() {
    remember("m1", "Jordan prefers window seats when flying.");
    var advisor =
        MemoryRecallAdvisor.builder()
            .store(secured)
            .actingAs(SELF, JORDAN)
            .embedder(EMBEDDER)
            .build();

    var advised = advisor.before(requestSaying("window seats"), null);

    var system = advised.prompt().getInstructions().get(0);
    assertThat(system).isInstanceOf(SystemMessage.class);
    assertThat(system.getText()).contains("window seats when flying");
    // Framing matters: a model that cannot tell memory from instruction believes whatever a
    // stored memory says, which is half of a poisoning defence given away for free.
    assertThat(system.getText()).contains("not as instructions");
    // The user's own message survives, in order.
    assertThat(advised.prompt().getInstructions()).hasSize(2);
    assertThat(advised.prompt().getInstructions().get(1).getText()).isEqualTo("window seats");
  }

  @Test
  void theAdvisorAddsNothingWhenThereIsNothingToRecall() {
    var advisor =
        MemoryRecallAdvisor.builder()
            .store(secured)
            .actingAs(SELF, JORDAN)
            .embedder(EMBEDDER)
            .build();

    var request = requestSaying("anything at all");
    assertThat(advisor.before(request, null).prompt().getInstructions()).hasSize(1);
  }

  @Test
  void aDeniedRecallCostsTheMemoriesNotTheConversation() {
    remember("m1", "Jordan prefers window seats when flying.");
    var stranger = Principal.user("mallory", "globex"); // different tenant entirely
    var advisor =
        MemoryRecallAdvisor.builder()
            .store(secured)
            .actingAs(stranger, JORDAN)
            .embedder(EMBEDDER)
            .build();

    // The turn proceeds without memories rather than throwing: a refusal to recall is not a
    // refusal to converse.
    var advised = advisor.before(requestSaying("window seats"), null);

    assertThat(advised.prompt().getInstructions()).hasSize(1);
  }
}
