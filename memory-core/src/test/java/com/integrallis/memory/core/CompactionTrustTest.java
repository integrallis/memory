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
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Compaction applies admission's trust gate and honours pins (#268): a lower-trust survivor or
 * summary does not retire a higher-trust record, and a pinned record is never retired by a
 * summariser. Each record kept for either reason is a REFUSED journal line and a count.
 */
class CompactionTrustTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
  private static final Instant NOW = Instant.parse("2026-06-01T00:00:00Z");
  private static final Summarizer SUMMARIZER =
      (texts, instruction) -> "Consolidated " + texts.size() + " older memories.";

  private final List<AdmissionJournal.Entry> lines = new ArrayList<>();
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

  private void remember(
      String id, String content, String typeId, Instant at, Map<String, String> meta, float... v) {
    store.remember(MemoryRecord.create(id, SCOPE, typeId, content, meta, at), v);
  }

  private static Map<String, String> trust(Trust level) {
    return Map.of(Trust.TRUST_KEY, level.declared());
  }

  private boolean current(String id) {
    return store.get(SCOPE, id).orElseThrow().validity().isValidAt(NOW);
  }

  private List<AdmissionJournal.Entry> refusalsOf(String id) {
    return lines.stream()
        .filter(line -> line.outcome() == AdmissionJournal.Outcome.REFUSED)
        .filter(line -> line.recordId().equals(id))
        .toList();
  }

  private Compaction.CompactionStats consolidateEpisodes() {
    return compaction.consolidateOlderThan(
        store,
        SCOPE,
        MemoryType.EPISODIC.id(),
        Duration.ofDays(30),
        3,
        SUMMARIZER,
        text -> new float[] {0.5f, 0.5f, 0},
        NOW);
  }

  // --- deduplication -------------------------------------------------------

  /**
   * The survivor is the copy {@code MemoryStore.duplicateSurvivor} elects, so the later
   * AUTHORITATIVE record is compared from and retires the earlier REPORTED one. It used to be kept
   * by the trust gate beside the REPORTED copy, which then also stayed current.
   */
  @Test
  void anAuthoritativeRecordWrittenLaterRetiresAnEarlierReportedRestatement() {
    remember(
        "reported",
        "Jordan's badge number is 4417.",
        MemoryType.SEMANTIC.id(),
        T0,
        trust(Trust.REPORTED),
        1,
        0,
        0);
    remember(
        "authoritative",
        "Jordan's badge number is 4417.",
        MemoryType.SEMANTIC.id(),
        T0.plus(Duration.ofDays(3)),
        trust(Trust.AUTHORITATIVE),
        1,
        0,
        0);

    var stats = compaction.deduplicate(store, SCOPE, 0.95, NOW);

    assertThat(current("authoritative")).isTrue();
    assertThat(current("reported")).isFalse();
    assertThat(stats.deduplicated()).isEqualTo(1);
    assertThat(stats.keptByTrust()).isZero();
    assertThat(refusalsOf("authoritative")).isEmpty();
  }

  @Test
  void anAuthoritativeOriginalStillRetiresALaterReportedRestatement() {
    remember(
        "authoritative",
        "Jordan's badge number is 4417.",
        MemoryType.SEMANTIC.id(),
        T0,
        trust(Trust.AUTHORITATIVE),
        1,
        0,
        0);
    remember(
        "reported",
        "Jordan's badge number is 4417.",
        MemoryType.SEMANTIC.id(),
        T0.plus(Duration.ofDays(3)),
        trust(Trust.REPORTED),
        1,
        0,
        0);

    var stats = compaction.deduplicate(store, SCOPE, 0.95, NOW);

    assertThat(current("authoritative")).isTrue();
    assertThat(current("reported")).isFalse();
    assertThat(stats.deduplicated()).isEqualTo(1);
    assertThat(stats.keptByTrust()).isZero();
  }

  /**
   * A pinned copy of lower trust than the survivor is kept beside it. A pin never elects (#526
   * review), so a pinned copy of equal trust is kept beside the earlier survivor the same way.
   */
  @Test
  void aPinnedRestatementIsNotRetiredByDeduplication() {
    remember(
        "original",
        "Jordan prefers window seats.",
        MemoryType.SEMANTIC.id(),
        T0,
        trust(Trust.AUTHORITATIVE),
        1,
        0,
        0);
    remember(
        "pinned",
        "Jordan prefers window seats.",
        MemoryType.SEMANTIC.id(),
        T0.plusSeconds(60),
        Map.of(LifecycleMaintenance.PINNED_KEY, "true"),
        1,
        0,
        0);

    var stats = compaction.deduplicate(store, SCOPE, 0.95, NOW);

    assertThat(current("pinned")).isTrue();
    assertThat(stats.keptPinned()).isEqualTo(1);
    assertThat(refusalsOf("pinned")).singleElement();
  }

  // --- consolidation -------------------------------------------------------

  @Test
  void aConsolidationOverAMixLeavesTheAuthoritativeRecordsCurrent() {
    for (var i = 0; i < 4; i++) {
      remember(
          "r" + i,
          "Reported episode " + i,
          MemoryType.EPISODIC.id(),
          T0.plus(Duration.ofDays(i)),
          trust(Trust.REPORTED),
          1,
          i * 0.01f,
          0);
    }
    remember(
        "auth",
        "The signed contract starts on 1 March.",
        MemoryType.EPISODIC.id(),
        T0.plus(Duration.ofDays(5)),
        trust(Trust.AUTHORITATIVE),
        0,
        1,
        0);

    var stats = consolidateEpisodes();

    assertThat(current("auth")).isTrue();
    for (var i = 0; i < 4; i++) {
      assertThat(current("r" + i)).isFalse();
    }
    assertThat(stats.consolidated()).isEqualTo(4);
    assertThat(stats.keptByTrust()).isEqualTo(1);
    var summary =
        store.records(SCOPE).stream()
            .filter(
                record ->
                    "CONSOLIDATION"
                        .equals(
                            record
                                .metadata()
                                .get(com.integrallis.memory.api.provenance.WriteAuthority.KEY)))
            .findFirst()
            .orElseThrow();
    // The summary derives only from what it retires, and carries their ceiling and its authority.
    assertThat(Derivation.sourceIdsOf(summary)).containsExactly("r0", "r1", "r2", "r3");
    assertThat(Trust.of(summary.metadata())).isEqualTo(Trust.REPORTED);
    assertThat(WriteAuthority.of(summary.metadata())).contains(WriteAuthority.CONSOLIDATION);
    assertThat(refusalsOf("auth")).singleElement();
  }

  @Test
  void anUntrustedEpisodeLowersTheCeilingSoTheReportedOnesAreKept() {
    for (var i = 0; i < 3; i++) {
      remember(
          "u" + i,
          "Pasted episode " + i,
          MemoryType.EPISODIC.id(),
          T0.plus(Duration.ofDays(i)),
          trust(Trust.UNTRUSTED),
          1,
          0,
          0);
    }
    remember(
        "rep",
        "Reported episode",
        MemoryType.EPISODIC.id(),
        T0.plus(Duration.ofDays(4)),
        new HashMap<>(),
        1,
        0,
        0);

    var stats = consolidateEpisodes();

    assertThat(current("rep")).isTrue();
    assertThat(stats.consolidated()).isEqualTo(3);
    assertThat(stats.keptByTrust()).isEqualTo(1);
  }

  @Test
  void aPinnedRecordSurvivesConsolidationAndIsCountedAsSkipped() {
    for (var i = 0; i < 4; i++) {
      remember(
          "e" + i,
          "Attended standup on day " + i,
          MemoryType.EPISODIC.id(),
          T0.plus(Duration.ofDays(i)),
          i == 2 ? Map.of(LifecycleMaintenance.PINNED_KEY, "true") : Map.of(),
          1,
          i * 0.01f,
          0);
    }

    var stats = consolidateEpisodes();

    assertThat(current("e2")).isTrue();
    assertThat(stats.keptPinned()).isEqualTo(1);
    assertThat(stats.consolidated()).isEqualTo(3);
    assertThat(refusalsOf("e2"))
        .singleElement()
        .satisfies(line -> assertThat(line.detail()).contains("pinned"));
  }

  @Test
  void tooFewFoldableAfterKeepingFoldsNothing() {
    for (var i = 0; i < 3; i++) {
      remember(
          "e" + i,
          "Episode " + i,
          MemoryType.EPISODIC.id(),
          T0.plus(Duration.ofDays(i)),
          i == 0 ? Map.of(LifecycleMaintenance.PINNED_KEY, "true") : Map.of(),
          1,
          0,
          0);
    }

    var stats = consolidateEpisodes();

    assertThat(stats.summariesWritten()).isZero();
    assertThat(stats.keptPinned()).isEqualTo(1);
    assertThat(store.records(SCOPE)).allMatch(r -> r.validity().isValidAt(NOW));
  }

  @Test
  void uniformTrustRetiresExactlyWhatItRetiredBefore() {
    // The inert check in miniature: one authority, one trust level, no pins.
    for (var i = 0; i < 5; i++) {
      remember(
          "e" + i,
          "Attended standup on day " + i,
          MemoryType.EPISODIC.id(),
          T0.plus(Duration.ofDays(i)),
          Map.of(),
          1,
          i * 0.01f,
          0);
    }

    var stats = consolidateEpisodes();

    assertThat(stats.consolidated()).isEqualTo(5);
    assertThat(stats.keptByTrust()).isZero();
    assertThat(stats.keptPinned()).isZero();
    assertThat(lines).noneMatch(line -> line.outcome() == AdmissionJournal.Outcome.REFUSED);
  }
}
