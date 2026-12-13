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
package com.integrallis.memory.facade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.AgentGrant;
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.security.SecuredMemoryStore;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The read a consolidation tier rebuilds its progress from (review of #637): {@link
 * Memory#consolidation} is public, so a caller may build a tier as one agent over another agent's
 * scope. That read must keep the caller's grant cap and journal the grant it used, and must refuse
 * a principal outside the scope's tenant, as every other read does. The system's own tiers (its
 * agent over its own scope, or the segment's tier) read without journalling (#581).
 */
class ConsolidationTierReadTest {

  private static final MemoryScope TEAM = MemoryScope.of("acme", "team");
  private static final Principal ALPHA = Principal.agent("alpha", "acme", "team");
  private static final Principal BETA = Principal.agent("beta", "acme", "team");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[64];
          for (var word : text.toLowerCase(java.util.Locale.ROOT).split("[^a-z0-9]+")) {
            if (!word.isEmpty()) {
              vector[Math.floorMod(word.hashCode(), 64)] += 1;
            }
          }
          return vector;
        }

        @Override
        public int dimension() {
          return 64;
        }
      };

  private final Memory memory =
      Memory.builder()
          .embedder(EMBEDDER)
          .clock(Clock.fixed(T0.plusSeconds(3_600), ZoneOffset.UTC))
          .build();
  private final List<String> summarized = new ArrayList<>();
  private final Summarizer recording =
      (texts, instruction) -> {
        summarized.addAll(texts);
        return String.join("\n", texts);
      };

  @AfterEach
  void tearDown() {
    memory.close();
  }

  private void storeAsBeta(String id, String text, int second) {
    memory.remember(
        BETA,
        MemoryRecord.create(
            id,
            TEAM.withAgent("beta"),
            "episodic",
            text,
            Map.of(WriteAuthority.KEY, WriteAuthority.AGENT.name()),
            T0.plusSeconds(second)));
  }

  @Test
  void aTierBuiltAsAnotherAgentReadsNoMoreThanTheGrantsCapAndJournalsIt() {
    storeAsBeta("b1", "BETA audit starts in May.", 1);
    storeAsBeta("b2", "BETA auditor is Dana.", 2);
    storeAsBeta("b3", "BETA budget is frozen.", 3);
    memory
        .secured()
        .isolation(
            new IsolationPolicy(false, false, true, List.of(new AgentGrant("alpha", "beta", 1))));
    var lines = new ArrayList<AdmissionJournal.Entry>();
    memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));

    var tier = memory.consolidation(ALPHA, TEAM.withAgent("beta"), recording, 10, 10);
    try {
      tier.rebuildPending(T0.plusSeconds(10));
    } catch (RuntimeException refusedAdmission) {
      // alpha may not write into beta's scope; what matters is what the summarizer was handed.
    }

    assertThat(summarized.stream().filter(text -> text.startsWith("BETA")).count())
        .as("the summarizer sees at most the grant's cap of beta's records: %s", summarized)
        .isLessThanOrEqualTo(1);
    assertThat(lines)
        .as("the grant the read used is journalled")
        .anyMatch(line -> line.outcome() == AdmissionJournal.Outcome.GRANT_USED);
  }

  @Test
  void collidingAgentPrefixesDoNotShareAConsolidationHierarchyWithoutAgentPrivacy() {
    var first = Principal.agent("alpha:beta", "acme", "team");
    var second = Principal.agent("alpha_beta", "acme", "team");
    var firstScope = TEAM.withAgent(first.id());
    for (int i = 1; i <= 4; i++) {
      memory.remember(
          first,
          MemoryRecord.create(
              "source-" + i,
              firstScope,
              "episodic",
              "Delivery milestone " + i + " is complete.",
              Map.of(WriteAuthority.KEY, WriteAuthority.AGENT.name()),
              T0.plusSeconds(i)));
    }
    var firstTier = memory.consolidation(first, firstScope, recording, 2, 2);
    firstTier.flush(T0.plusSeconds(10));
    var firstGlobal = firstTier.globalSummaryId();
    assertThat(firstGlobal).isNotNull();

    var secondTier = memory.consolidation(second, TEAM.withAgent(second.id()), recording, 2, 2);
    assertThat(secondTier.globalSummaryId()).isNull();
    assertThat(memory.get(first, firstScope, firstGlobal).orElseThrow().validity().isOpenValidity())
        .isTrue();
  }

  @Test
  void aTierBuiltOutsideTheScopesTenantIsRefused() {
    storeAsBeta("b1", "BETA audit starts in May.", 1);

    assertThatThrownBy(
            () ->
                memory.consolidation(
                    Principal.agent("consolidation", "other", "team"), TEAM, recording, 10, 10))
        .isInstanceOf(SecuredMemoryStore.AccessDeniedException.class);
  }
}
