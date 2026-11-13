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
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.packing.GreedyContextPacker;
import com.integrallis.memory.security.SecuredMemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;

/**
 * #73: Budgeted packing in {@link MemoryRecallAdvisor} — a hard token budget truncates by dropping
 * the tail, never silently.
 */
class MemoryRecallAdvisorBudgetTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Principal P = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
  private static final float[] EMBED = new float[] {1.0f, 0.0f};

  private MemoryStore store;
  private SecuredMemoryStore secured;

  @AfterEach
  void tearDown() {
    if (store != null) {
      store.close();
    }
  }

  private void buildStore() {
    store =
        new MemoryStore(
            new InMemoryDocumentStore(), new BruteForceVectorIndex(2), new Bm25TextIndex());
    secured = SecuredMemoryStore.withDefaults(store);
    store.admit(
        MemoryRecord.create("m1", SCOPE, MemoryType.SEMANTIC, "Jordan likes jazz.", Map.of(), T0),
        new float[] {0f, 0f},
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T0);
    store.admit(
        MemoryRecord.create(
            "m2", SCOPE, MemoryType.SEMANTIC, "Jordan lives in Portland.", Map.of(), T0),
        new float[] {0f, 0f},
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T0);
    store.admit(
        MemoryRecord.create(
            "m3", SCOPE, MemoryType.SEMANTIC, "Jordan has a cat named Mochi.", Map.of(), T0),
        new float[] {0f, 0f},
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T0);
    // Index is brute force over 2 dims; all zero-embedding are identical.
  }

  private ChatClientRequest userSays(String text) {
    return ChatClientRequest.builder().prompt(new Prompt(new UserMessage(text))).build();
  }

  @Test
  void noBudget_returnsAllMemories() {
    buildStore();
    var advisor =
        MemoryRecallAdvisor.builder()
            .store(secured)
            .actingAs(P, SCOPE)
            .embedder(text -> EMBED)
            .limit(5)
            .clock(Clock.fixed(T0, java.time.ZoneOffset.UTC))
            .build();

    var request = userSays("What do you know about Jordan?");
    var result = advisor.before(request, null);
    var system = result.prompt().getInstructions().getFirst();
    assertThat(system.getText()).contains("Jordan likes jazz.");
    assertThat(system.getText()).contains("Jordan lives in Portland.");
    assertThat(system.getText()).contains("cat named Mochi");
    assertThat(system.getText()).doesNotContain("[context:"); // no packer active
  }

  @Test
  void withBudget_packsToCeilingAndReportsUsage() {
    buildStore();
    var advisor =
        MemoryRecallAdvisor.builder()
            .store(secured)
            .actingAs(P, SCOPE)
            .embedder(text -> EMBED)
            .limit(5)
            .budgetTokens(
                100) // enough for header (~35 tokens) plus at least one memory (~7 tokens)
            .packer(new GreedyContextPacker())
            .clock(Clock.fixed(T0, java.time.ZoneOffset.UTC))
            .build();

    var request = userSays("What do you know about Jordan?");
    var result = advisor.before(request, null);
    var system = result.prompt().getInstructions().getFirst();

    // At least one memory should fit inside the budget; footer reports usage.
    String text = system.getText();
    assertThat(text).contains("Jordan likes jazz.");
    assertThat(text).contains("[context:");
    assertThat(text).contains("tokens,");
    assertThat(text).contains("memories]");
  }

  @Test
  void zeroBudget_actsLikeUnlimited_noPackerActive() {
    buildStore();
    var advisor =
        MemoryRecallAdvisor.builder()
            .store(secured)
            .actingAs(P, SCOPE)
            .embedder(text -> EMBED)
            .limit(5)
            .budgetTokens(0) // disabled
            .clock(Clock.fixed(T0, java.time.ZoneOffset.UTC))
            .build();

    var request = userSays("What do you know about Jordan?");
    var result = advisor.before(request, null);
    // Zero budget disables truncation but still recalls everything (old behavior).
    var text = result.prompt().getInstructions().getFirst().getText();
    assertThat(text).contains("Jordan likes jazz.");
    assertThat(text).doesNotContain("[context:"); // no packer active
  }
}
