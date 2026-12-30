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
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.text.TokenEstimator;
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
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    store.admit(
        MemoryRecord.create(
            "m2", SCOPE, MemoryType.SEMANTIC, "Jordan lives in Portland.", Map.of(), T0),
        new float[] {0f, 0f},
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    store.admit(
        MemoryRecord.create(
            "m3", SCOPE, MemoryType.SEMANTIC, "Jordan has a cat named Mochi.", Map.of(), T0),
        new float[] {0f, 0f},
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    // Index is brute force over 2 dims; all zero-embedding are identical.
  }

  private ChatClientRequest userSays(String text) {
    return ChatClientRequest.builder().prompt(new Prompt(new UserMessage(text))).build();
  }

  @Test
  void slicedBudgetChargesExistingPromptAndPreservesEveryOriginalMessage() {
    buildStore();
    var policy =
        com.integrallis.memory.api.packing.BudgetSlices.read(
            new java.io.StringReader(
                "version=advisor-v1\nfallback=facts\nshares.GENERAL=facts:1000\noverflow=facts,evidence,history,recent-turns\n"));
    var advisor =
        MemoryRecallAdvisor.builder()
            .store(secured)
            .actingAs(P, SCOPE)
            .embedder(text -> EMBED)
            .limit(5)
            .clock(Clock.fixed(T0, java.time.ZoneOffset.UTC))
            .header("")
            .budgetTokens(150)
            .estimator(String::length)
            .slices(policy)
            .build();
    var system = new org.springframework.ai.chat.messages.SystemMessage("s".repeat(60));
    var user = new UserMessage("What do you know about Jordan?");
    var request =
        ChatClientRequest.builder().prompt(new Prompt(java.util.List.of(system, user))).build();
    var result = advisor.before(request, null);
    var messages = result.prompt().getInstructions();
    assertThat(messages.getLast()).isSameAs(user);
    assertThat(messages.getFirst().getText()).startsWith(system.getText());
    assertThat(
            messages.stream()
                .map(org.springframework.ai.chat.messages.Message::getText)
                .collect(java.util.stream.Collectors.joining("\n\n"))
                .length())
        .isLessThanOrEqualTo(150);
    var oversized =
        ChatClientRequest.builder()
            .prompt(
                new Prompt(
                    java.util.List.of(
                        new org.springframework.ai.chat.messages.SystemMessage("s".repeat(200)),
                        user)))
            .build();
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> advisor.before(oversized, null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("fixed");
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
  void withBudget_dropsTheTailAndReportsWhatItKept() {
    buildStore();
    // One token per character, so the arithmetic is exact. The budget is exact too (owner
    // decision 2026-12-06): the whole injected text, separators and footer included, counts. It
    // is the two best-ranked memories with the header plus 40 (the footer here is under 40
    // characters), short of the 3 + 18 or more the third memory would add.
    TokenEstimator perChar = String::length;
    var query = "What do you know about Jordan?";
    // The order the advisor sees: the same recall it makes, so the tail is known, not assumed.
    var ranked =
        secured.recall(P, SCOPE, query, EMBED, 5, MemoryFilter.any(), T0).stream()
            .map(MemoryRecord::content)
            .toList();
    assertThat(ranked).as("all three memories are recalled before packing").hasSize(3);
    var budget =
        (com.integrallis.memory.core.packing.ContextAssembler.DEFAULT_HEADER
                    + "\n- "
                    + ranked.get(0)
                    + "\n- "
                    + ranked.get(1))
                .length()
            + 40;
    var advisor =
        MemoryRecallAdvisor.builder()
            .store(secured)
            .actingAs(P, SCOPE)
            .embedder(text -> EMBED)
            .limit(5)
            .budgetTokens(budget)
            .packer(new GreedyContextPacker())
            .estimator(perChar)
            .clock(Clock.fixed(T0, java.time.ZoneOffset.UTC))
            .build();

    var text =
        advisor.before(userSays(query), null).prompt().getInstructions().getFirst().getText();

    // The two best-ranked memories are packed; the tail one is dropped, and the footer says two.
    assertThat(text).contains(ranked.get(0), ranked.get(1));
    assertThat(text).doesNotContain(ranked.get(2));
    assertThat(text.length()).isLessThanOrEqualTo(budget);
    assertThat(text).endsWith("[context: " + text.length() + "/" + budget + " tokens, 2 memories]");
  }

  @Test
  void withBudget_roomForEverythingKeepsEverythingAndSaysSo() {
    buildStore();
    TokenEstimator perChar = String::length;
    var advisor =
        MemoryRecallAdvisor.builder()
            .store(secured)
            .actingAs(P, SCOPE)
            .embedder(text -> EMBED)
            .limit(5)
            .budgetTokens(1000)
            .packer(new GreedyContextPacker())
            .estimator(perChar)
            .clock(Clock.fixed(T0, java.time.ZoneOffset.UTC))
            .build();

    var text =
        advisor
            .before(userSays("What do you know about Jordan?"), null)
            .prompt()
            .getInstructions()
            .getFirst()
            .getText();

    // The control for the test above: the same store under a budget with room for all three.
    assertThat(text).contains("Jordan likes jazz.", "Jordan lives in Portland.", "cat named Mochi");
    assertThat(text).endsWith("[context: " + text.length() + "/1000 tokens, 3 memories]");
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
