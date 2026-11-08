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
package com.integrallis.memory.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.admission.WritePolicies;
import com.integrallis.memory.api.admission.WritePolicy;
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Compaction goes through the scope's write policy with authority {@code CONSOLIDATION} (#268), the
 * same check supersession and a scoped forget make. Before this, {@code may-supersede} without
 * {@code CONSOLIDATION} stopped a supersession and a forget but not a compaction pass, so one
 * setting meant two things on two paths.
 */
class CompactionPolicyTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
  private static final Instant NOW = Instant.parse("2026-06-01T00:00:00Z");

  private final List<AdmissionJournal.Entry> lines = new ArrayList<>();
  private final AtomicInteger summarizerCalls = new AtomicInteger();
  private final Summarizer summarizer =
      (texts, instruction) -> {
        summarizerCalls.incrementAndGet();
        return "Consolidated " + texts.size() + " older memories.";
      };
  private final Compaction compaction = new Compaction("curation");
  private MemoryStore store;

  @BeforeEach
  void setUp() {
    store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            null,
            RetrievalSettings.defaults().semanticOnly());
    store.admissionJournal(AdmissionJournal.inMemory(lines));
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  /** Every authority but CONSOLIDATION may supersede: the configuration the issue names. */
  private void forbidConsolidationFromRetiring() {
    store.writePolicies(
        WritePolicies.of(WritePolicy.of("ALL", "HUMAN,HOOK,VERIFIER,AGENT,AGENT_TOOL"), Map.of()));
  }

  private void remember(String id, String content, String typeId, Instant at, float... vector) {
    store.remember(MemoryRecord.create(id, SCOPE, typeId, content, Map.of(), at), vector);
  }

  private boolean current(String id) {
    return store.get(SCOPE, id).orElseThrow().validity().isValidAt(NOW);
  }

  private List<AdmissionJournal.Entry> refusals() {
    return lines.stream()
        .filter(line -> line.outcome() == AdmissionJournal.Outcome.REFUSED)
        .toList();
  }

  @Test
  void deduplicationUnderAPolicyThatForbidsConsolidationRetiresNothingAndJournalsTheRefusal() {
    remember("original", "Jordan prefers window seats.", MemoryType.SEMANTIC.id(), T0, 1, 0, 0);
    remember(
        "restatement",
        "Jordan likes to sit by the window.",
        MemoryType.SEMANTIC.id(),
        T0.plus(Duration.ofDays(30)),
        0.99f,
        0.14f,
        0);
    forbidConsolidationFromRetiring();
    lines.clear();

    var stats = compaction.deduplicate(store, SCOPE, 0.95, NOW);

    assertThat(stats.deduplicated()).isZero();
    assertThat(stats.refusedByPolicy()).isTrue();
    assertThat(stats.changedAnything()).isFalse();
    assertThat(current("original")).isTrue();
    assertThat(current("restatement")).isTrue();
    assertThat(refusals())
        .singleElement()
        .satisfies(
            line -> {
              assertThat(line.recordId()).isEqualTo(MemoryStore.COMPACTION_LINE);
              assertThat(line.authority()).contains(WriteAuthority.CONSOLIDATION);
              assertThat(line.detail()).contains("deduplicate").contains("CONSOLIDATION");
            });
    assertThat(lines).noneMatch(line -> line.outcome() == AdmissionJournal.Outcome.RETIRED);
  }

  @Test
  void consolidationUnderAPolicyThatForbidsConsolidationFoldsNothingAndCallsNoSummarizer() {
    for (var i = 0; i < 4; i++) {
      remember(
          "e" + i,
          "Attended standup on day " + i,
          MemoryType.EPISODIC.id(),
          T0.plus(Duration.ofDays(i)),
          1,
          i * 0.01f,
          0);
    }
    forbidConsolidationFromRetiring();
    lines.clear();

    var stats =
        compaction.consolidateOlderThan(
            store,
            SCOPE,
            MemoryType.EPISODIC.id(),
            Duration.ofDays(30),
            3,
            summarizer,
            text -> new float[] {0.5f, 0.5f, 0},
            NOW);

    assertThat(stats.consolidated()).isZero();
    assertThat(stats.summariesWritten()).isZero();
    assertThat(stats.refusedByPolicy()).isTrue();
    // Refused before the summarizer is asked: a refused pass must not spend a model call.
    assertThat(summarizerCalls).hasValue(0);
    assertThat(store.records(SCOPE)).hasSize(4).allMatch(r -> r.validity().isValidAt(NOW));
    assertThat(refusals())
        .singleElement()
        .satisfies(
            line -> {
              assertThat(line.recordId()).isEqualTo(MemoryStore.COMPACTION_LINE);
              assertThat(line.detail()).contains("consolidate");
            });
  }

  @Test
  void aPolicyThatForbidsConsolidationFromAdmittingAlsoRefusesConsolidation() {
    // Consolidation writes a summary as well as retiring: it needs both, as a re-key does.
    for (var i = 0; i < 3; i++) {
      remember(
          "e" + i, "Episode " + i, MemoryType.EPISODIC.id(), T0.plus(Duration.ofDays(i)), 1, 0, 0);
    }
    store.writePolicies(WritePolicies.of(WritePolicy.of("HUMAN,AGENT", "ALL"), Map.of()));
    lines.clear();

    var stats =
        compaction.consolidateOlderThan(
            store,
            SCOPE,
            MemoryType.EPISODIC.id(),
            Duration.ofDays(30),
            3,
            summarizer,
            text -> new float[] {0.5f, 0.5f, 0},
            NOW);

    assertThat(stats.refusedByPolicy()).isTrue();
    assertThat(stats.summariesWritten()).isZero();
    assertThat(refusals()).hasSize(1);
  }

  @Test
  void aPerScopeOverrideGovernsOnlyItsScope() {
    var other = MemoryScope.of("acme", "riley");
    store.writePolicies(WritePolicies.parse("ALL", "ALL", "acme/jordan=ALL/HUMAN"));
    store.remember(
        MemoryRecord.create("a", other, MemoryType.SEMANTIC.id(), "Riley likes tea.", Map.of(), T0),
        new float[] {1, 0, 0});
    store.remember(
        MemoryRecord.create(
            "b",
            other,
            MemoryType.SEMANTIC.id(),
            "Riley enjoys tea.",
            Map.of(),
            T0.plusSeconds(60)),
        new float[] {1, 0, 0});

    assertThat(compaction.deduplicate(store, other, 0.95, NOW).deduplicated()).isEqualTo(1);
  }

  @Test
  void thePermissiveDefaultIsUnchanged() {
    remember("original", "Jordan prefers window seats.", MemoryType.SEMANTIC.id(), T0, 1, 0, 0);
    remember(
        "restatement",
        "Jordan likes windows.",
        MemoryType.SEMANTIC.id(),
        T0.plusSeconds(60),
        0.99f,
        0.14f,
        0);

    var stats = compaction.deduplicate(store, SCOPE, 0.95, NOW);

    assertThat(stats.deduplicated()).isEqualTo(1);
    assertThat(stats.refusedByPolicy()).isFalse();
    assertThat(refusals()).isEmpty();
  }
}
