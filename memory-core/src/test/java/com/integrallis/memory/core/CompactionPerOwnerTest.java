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
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.security.AccessPolicy;
import com.integrallis.memory.api.security.Sensitivity;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #574: folding per owner. With {@code perOwner} set (a host does so while agent memories are
 * private), each agent's episodes fold into a summary in that agent's scope carrying their access
 * policy, episodes no agent wrote into a summary of their own, and an owner below the minimum is
 * not folded. Without it the segment folds as one owner, as before.
 */
class CompactionPerOwnerTest {

  private static final MemoryScope SEGMENT = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
  private static final Instant NOW = Instant.parse("2026-06-01T00:00:00Z");
  private static final Summarizer JOIN =
      (texts, instruction) -> "SUMMARY<" + String.join(" | ", texts) + ">";

  private final MemoryStore store =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(3),
          new Bm25TextIndex(),
          RetrievalSettings.defaults());
  private final Compaction compaction = new Compaction("curation");
  private final List<AdmissionJournal.Entry> lines = new java.util.ArrayList<>();
  private int clock;

  @org.junit.jupiter.api.BeforeEach
  void setUp() {
    store.admissionJournal(AdmissionJournal.inMemory(lines));
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  private void episode(String id, String agent, AccessPolicy access, Map<String, String> meta) {
    var scope = agent == null ? SEGMENT : SEGMENT.withAgent(agent);
    store.remember(
        MemoryRecord.create(
                id,
                scope,
                MemoryType.EPISODIC.id(),
                id + " happened",
                meta,
                T0.plus(Duration.ofMinutes(clock++)))
            .withAccess(access),
        new float[] {1, 0, 0});
  }

  private void episode(String id, String agent) {
    episode(id, agent, AccessPolicy.defaults(), Map.of());
  }

  private Compaction.CompactionStats fold(boolean perOwner) {
    return compaction.consolidateOlderThan(
        store,
        SEGMENT,
        MemoryType.EPISODIC.id(),
        Duration.ofDays(1),
        3,
        JOIN,
        text -> new float[] {1, 0, 0},
        NOW,
        0,
        summary -> {},
        perOwner);
  }

  private List<MemoryRecord> summaries() {
    return store.records(SEGMENT).stream()
        .filter(r -> r.metadata().containsKey(Compaction.SUMMARY_KEY))
        .toList();
  }

  private static List<String> folded(MemoryRecord summary) {
    return List.of(summary.metadata().get(Compaction.DERIVED_FROM_KEY).split(","));
  }

  @Test
  void eachOwnerFoldsIntoASummaryItOwns() {
    for (var i = 0; i < 3; i++) {
      episode("a" + i, "alpha");
      episode("b" + i, "beta");
      episode("u" + i, null);
    }

    var stats = fold(true);

    assertThat(stats.summariesWritten()).isEqualTo(3);
    assertThat(stats.consolidated()).isEqualTo(9);
    assertThat(stats.examined()).isEqualTo(9);
    var byOwner = new java.util.HashMap<Optional<String>, MemoryRecord>();
    summaries().forEach(s -> assertThat(byOwner.put(s.scope().agentId(), s)).isNull());
    assertThat(folded(byOwner.get(Optional.of("alpha")))).containsExactly("a0", "a1", "a2");
    assertThat(folded(byOwner.get(Optional.of("beta")))).containsExactly("b0", "b1", "b2");
    assertThat(folded(byOwner.get(Optional.empty()))).containsExactly("u0", "u1", "u2");
    assertThat(byOwner.get(Optional.of("alpha")).scope()).isEqualTo(SEGMENT.withAgent("alpha"));
    assertThat(byOwner.get(Optional.empty()).scope()).isEqualTo(SEGMENT);
    // Each source names its own owner's summary.
    for (var summary : summaries()) {
      for (var id : folded(summary)) {
        var source = store.get(SEGMENT, id).orElseThrow();
        assertThat(source.validity().isValidAt(NOW)).isFalse();
        assertThat(source.validity().invalidations().iterator().next().provenanceRef())
            .contains(summary.id());
      }
    }
  }

  @Test
  void anOwnerBelowTheMinimumIsNotFoldedIntoAnothersSummary() {
    episode("a0", "alpha");
    episode("a1", "alpha");
    for (var i = 0; i < 3; i++) {
      episode("b" + i, "beta");
    }

    var stats = fold(true);

    assertThat(stats.summariesWritten()).isEqualTo(1);
    assertThat(stats.consolidated()).isEqualTo(3);
    assertThat(summaries())
        .singleElement()
        .satisfies(s -> assertThat(folded(s)).containsExactly("b0", "b1", "b2"));
    assertThat(store.get(SEGMENT, "a0").orElseThrow().validity().isValidAt(NOW)).isTrue();
    assertThat(store.get(SEGMENT, "a1").orElseThrow().validity().isValidAt(NOW)).isTrue();
  }

  @Test
  void episodesOfDifferentAccessFoldApartAndTheSummaryCarriesTheirs() {
    var confidential = AccessPolicy.defaults().withSensitivity(Sensitivity.CONFIDENTIAL);
    for (var i = 0; i < 3; i++) {
      episode("c" + i, "alpha", confidential, Map.of());
      episode("p" + i, "alpha");
    }

    var stats = fold(true);

    assertThat(stats.summariesWritten()).isEqualTo(2);
    for (var summary : summaries()) {
      assertThat(summary.scope()).isEqualTo(SEGMENT.withAgent("alpha"));
      var sources = folded(summary).stream().map(id -> store.get(SEGMENT, id).orElseThrow());
      assertThat(sources).allSatisfy(s -> assertThat(s.access()).isEqualTo(summary.access()));
    }
    assertThat(summaries())
        .extracting(MemoryRecord::access)
        .containsExactlyInAnyOrder(confidential, AccessPolicy.defaults());
  }

  @Test
  void aKeptSourceNamesItsOwnOwnersSummaryAsTheStandIn() {
    episode("a0", "alpha");
    episode("a1", "alpha");
    episode("a2", "alpha");
    episode(
        "a3", "alpha", AccessPolicy.defaults(), Map.of(LifecycleMaintenance.PINNED_KEY, "true"));
    for (var i = 0; i < 3; i++) {
      episode("b" + i, "beta");
    }

    var stats = fold(true);

    assertThat(stats.keptPinned()).isEqualTo(1);
    var alphaSummary =
        summaries().stream()
            .filter(s -> s.scope().agentId().equals(Optional.of("alpha")))
            .findFirst()
            .orElseThrow();
    // The pinned source is still current, and the journal line that kept it names alpha's summary,
    // never beta's.
    assertThat(store.get(SEGMENT, "a3").orElseThrow().validity().isValidAt(NOW)).isTrue();
    assertThat(
            lines.stream()
                .filter(line -> line.outcome() == AdmissionJournal.Outcome.REFUSED)
                .filter(line -> line.recordId().equals("a3"))
                .toList())
        .singleElement()
        .satisfies(line -> assertThat(line.otherId()).contains(alphaSummary.id()));
  }

  @Test
  void withoutPerOwnerAPassScopedToAnAgentNeverWritesOtherAgentsEpisodesIntoItsScope() {
    // #629 item 1: the pass reads the whole segment, so a library pass over SEGMENT.withAgent
    // ("alpha") folded beta's episodes into a summary alpha owns; with agent privacy turned on
    // later, alpha read beta's content as its own. The summary goes to the segment instead, where
    // the restated-agents rule judges it by the owners of what it folds.
    episode("a0", "alpha");
    episode("a1", "alpha");
    episode("b0", "beta");
    episode("b1", "beta");

    compaction.consolidateOlderThan(
        store,
        SEGMENT.withAgent("alpha"),
        MemoryType.EPISODIC.id(),
        Duration.ofDays(1),
        3,
        JOIN,
        text -> new float[] {1, 0, 0},
        NOW,
        0,
        summary -> {},
        false);

    assertThat(summaries()).hasSize(1);
    var summary = summaries().getFirst();
    assertThat(folded(summary)).containsExactlyInAnyOrder("a0", "a1", "b0", "b1");
    assertThat(summary.scope().agentId()).as("owned by no agent").isEmpty();
    assertThat(summary.scope()).isEqualTo(SEGMENT);
  }

  @Test
  void withoutPerOwnerTheSegmentFoldsAsOneOwnerAsBefore() {
    for (var i = 0; i < 3; i++) {
      episode("a" + i, "alpha");
      episode("b" + i, "beta");
    }

    var stats = fold(false);

    assertThat(stats.summariesWritten()).isEqualTo(1);
    assertThat(summaries())
        .singleElement()
        .satisfies(
            s -> {
              assertThat(s.scope()).isEqualTo(SEGMENT);
              assertThat(folded(s)).hasSize(6);
            });
  }

  @Test
  void withoutPerOwnerConfidentialEpisodesNeverFoldIntoADefaultAccessSummary() {
    // #611: three CONFIDENTIAL episodes and one default episode folded into one summary written
    // SEGMENT/INTERNAL with no owner, readable by anyone without the clearance.
    var confidential = AccessPolicy.defaults().withSensitivity(Sensitivity.CONFIDENTIAL);
    for (var i = 0; i < 3; i++) {
      episode("c" + i, null, confidential, Map.of());
    }
    episode("d0", null);

    var stats = fold(false);

    assertThat(stats.summariesWritten()).isEqualTo(1);
    assertThat(summaries())
        .singleElement()
        .satisfies(
            s -> {
              assertThat(s.scope()).isEqualTo(SEGMENT);
              assertThat(folded(s)).containsExactly("c0", "c1", "c2");
              assertThat(s.access()).isEqualTo(confidential);
            });
    // The default episode, alone below the minimum, is not folded into the confidential summary.
    assertThat(store.get(SEGMENT, "d0").orElseThrow().validity().isValidAt(NOW)).isTrue();
  }

  @Test
  void withoutPerOwnerPrivateEpisodesFoldIntoASummaryOnlyTheirOwnerReads() {
    // #611: three episodes PRIVATE to kim folded into a SEGMENT/INTERNAL summary.
    var kims = AccessPolicy.ownedBy("kim");
    for (var i = 0; i < 3; i++) {
      episode("k" + i, null, kims, Map.of());
    }

    var stats = fold(false);

    assertThat(stats.summariesWritten()).isEqualTo(1);
    assertThat(summaries())
        .singleElement()
        .satisfies(
            s -> {
              assertThat(folded(s)).containsExactly("k0", "k1", "k2");
              assertThat(s.access()).isEqualTo(kims);
            });
  }

  @Test
  void noSummaryIsReadableMoreWidelyThanAnyOfItsSources() {
    // The invariant over a mixed segment, in both modes: every summary's access is the narrowest of
    // its sources' (AccessPolicy.narrowest, the rule every derived record follows).
    var policies =
        List.of(
            AccessPolicy.defaults(),
            AccessPolicy.defaults().withSensitivity(Sensitivity.CONFIDENTIAL),
            AccessPolicy.ownedBy("kim"),
            AccessPolicy.ownedBy("lee"),
            AccessPolicy.defaults()
                .withVisibility(com.integrallis.memory.api.security.Visibility.TENANT));
    for (var perOwner : List.of(false, true)) {
      var n = 0;
      for (var policy : policies) {
        for (var i = 0; i < 3; i++) {
          episode("m" + perOwner + "-" + n++, perOwner ? "alpha" : null, policy, Map.of());
        }
      }
      fold(perOwner);
    }

    // One summary per policy in each mode.
    assertThat(summaries()).hasSize(policies.size() * 2);
    for (var summary : summaries()) {
      var sources =
          folded(summary).stream()
              .map(id -> store.get(SEGMENT, id).orElseThrow().access())
              .toList();
      assertThat(summary.access())
          .as(summary.id())
          .isEqualTo(AccessPolicy.narrowest(sources, SEGMENT.scopeId()));
    }
  }

  @Test
  void aPinnedRecordInAPartitionTooSmallToFoldIsNotCountedAsKept() {
    // Review of #627: keptPinned counts records the pass would have retired and kept, each backed
    // by a journal line. A lone pinned CONFIDENTIAL episode sits in its own partition, which never
    // reaches the minimum, so the pass would never have retired it.
    for (var i = 0; i < 3; i++) {
      episode("d" + i, null);
    }
    episode(
        "p0",
        null,
        AccessPolicy.defaults().withSensitivity(Sensitivity.CONFIDENTIAL),
        Map.of(LifecycleMaintenance.PINNED_KEY, "true"));
    var before = lines.size();

    var stats = fold(false);

    assertThat(stats.summariesWritten()).isEqualTo(1);
    assertThat(stats.keptPinned()).isZero();
    assertThat(lines.subList(before, lines.size()))
        .noneMatch(line -> line.toString().contains("p0"));
  }

  @Test
  void rerunningAPassOverMixedAccessWritesAndJournalsNothingNew() {
    var confidential = AccessPolicy.defaults().withSensitivity(Sensitivity.CONFIDENTIAL);
    for (var i = 0; i < 3; i++) {
      episode("c" + i, null, confidential, Map.of());
      episode("d" + i, null);
    }
    episode("k0", null, AccessPolicy.ownedBy("kim"), Map.of());
    var first = fold(false);
    var afterFirst = lines.size();

    var second = fold(false);

    assertThat(first.summariesWritten()).isEqualTo(2);
    assertThat(second.summariesWritten()).isZero();
    assertThat(second.consolidated()).isZero();
    assertThat(lines).hasSize(afterFirst);
  }
}
