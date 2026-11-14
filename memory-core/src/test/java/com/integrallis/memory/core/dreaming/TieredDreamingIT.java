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
package com.integrallis.memory.core.dreaming;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * #393: Learned dreaming hierarchy — L0 observations → L1 session summaries → L2 cross-session
 * abstractions, with archival forgetting.
 *
 * <p>These are integration-level tests: each validates one tier transition, and the final test
 * composes the full pipeline through {@link StagedDream}.
 */
class TieredDreamingIT {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-03-02T00:00:00Z");
  private static final Instant T_OLD = Instant.parse("2026-01-01T00:00:00Z");
  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-04-01T00:00:00Z"), java.time.ZoneOffset.UTC);

  // ------------------------------------------------------------------- L0 → L1

  @Test
  void sessionSummarizerCondensesObservationsFromOneSessionIntoAL1Summary() {
    var r1 =
        MemoryRecord.create("a", SCOPE, MemoryType.EPISODIC, "user likes dark mode", Map.of(), T0);
    var r2 =
        MemoryRecord.create(
            "b", SCOPE, MemoryType.EPISODIC, "user prefers tabs over spaces", Map.of(), T0);
    var generation = new Generation(SCOPE, List.of(r1, r2), java.util.Optional.empty());
    var transcript =
        new Transcript(
            "s1",
            List.of(
                MemoryMessage.user("user likes dark mode and user prefers tabs over spaces", T0)));

    var stage = DreamStages.of(CLOCK).sessionSummarizer();
    var changes = stage.propose(generation, List.of(transcript));

    assertThat(changes).hasSize(1);
    var change = changes.getFirst();
    assertThat(change.operation()).isEqualTo(Change.Operation.ADD);
    assertThat(change.record()).isPresent();
    var record = change.record().get();
    assertThat(record.metadata().get(SessionSummarizerStage.TIER_KEY))
        .isEqualTo(SessionSummarizerStage.TIER_L1);
    assertThat(record.metadata().get(Derivation.DERIVED_FROM_KEY)).contains("a").contains("b");
    assertThat(record.content()).contains("Session s1");
    assertThat(change.deliberation().stage()).isEqualTo("session-summarizer");
  }

  @Test
  void sessionSummarizerProducesSeparateSummariesForEachSession() {
    var r1 = MemoryRecord.create("a", SCOPE, MemoryType.EPISODIC, "topic alpha", Map.of(), T0);
    var generation = new Generation(SCOPE, List.of(r1), java.util.Optional.empty());
    var t1 = new Transcript("s1", List.of(MemoryMessage.user("topic alpha mentioned here", T0)));
    var t2 = new Transcript("s2", List.of(MemoryMessage.user("topic alpha again", T0)));

    var stage = DreamStages.of(CLOCK).sessionSummarizer();
    var changes = stage.propose(generation, List.of(t1, t2));

    assertThat(changes).hasSize(2);
    var sessionIds =
        changes.stream()
            .map(c -> c.record().get().content())
            .filter(c -> c.contains("Session"))
            .toList();
    assertThat(sessionIds).anyMatch(s -> s.contains("s1"));
    assertThat(sessionIds).anyMatch(s -> s.contains("s2"));
  }

  @Test
  void sessionSummarizerProducesNothingWhenNoObservationsMatchTranscript() {
    var r1 =
        MemoryRecord.create("a", SCOPE, MemoryType.EPISODIC, "unrelated content", Map.of(), T0);
    var generation = new Generation(SCOPE, List.of(r1), java.util.Optional.empty());
    var transcript =
        new Transcript("s1", List.of(MemoryMessage.user("nothing about the record", T0)));

    var stage = DreamStages.of(CLOCK).sessionSummarizer();
    var changes = stage.propose(generation, List.of(transcript));

    assertThat(changes).isEmpty();
  }

  @Test
  void sessionSummarizerSkipsSupersededRecords() {
    var r1 = MemoryRecord.create("a", SCOPE, MemoryType.EPISODIC, "old fact", Map.of(), T0);
    var r1superseded = r1.withValidity(r1.validity().supersede(T1));
    var generation = new Generation(SCOPE, List.of(r1superseded), java.util.Optional.empty());
    var transcript = new Transcript("s1", List.of(MemoryMessage.user("old fact", T0)));

    var stage = DreamStages.of(CLOCK).sessionSummarizer();
    var changes = stage.propose(generation, List.of(transcript));

    assertThat(changes).isEmpty();
  }

  @Test
  void sessionSummarizerAlreadyTieredRecordsAreExcludedFromL0() {
    var r1 = MemoryRecord.create("a", SCOPE, MemoryType.EPISODIC, "alpha", Map.of(), T0);
    var rL1 =
        MemoryRecord.create(
            "b",
            SCOPE,
            MemoryType.SEMANTIC,
            "summary",
            Map.of(SessionSummarizerStage.TIER_KEY, "L1"),
            T0);
    var generation = new Generation(SCOPE, List.of(r1, rL1), java.util.Optional.empty());
    var t1 = new Transcript("s1", List.of(MemoryMessage.user("alpha and summary", T0)));

    var stage = DreamStages.of(CLOCK).sessionSummarizer();
    var changes = stage.propose(generation, List.of(t1));

    assertThat(changes).hasSize(1);
    var derived = changes.getFirst().record().get().metadata().get(Derivation.DERIVED_FROM_KEY);
    assertThat(derived).contains("a");
    assertThat(derived).doesNotContain("b"); // L1 is excluded from L0 pool
  }

  // ------------------------------------------------------------------- L1 → L2

  @Test
  void crossSessionAbstractorCreatesL2AbstractionFromMultipleL1Summaries() {
    var s1 =
        MemoryRecord.create(
            "l1-a",
            SCOPE,
            MemoryType.SEMANTIC,
            "Session s1 observations covering: dark mode.",
            Map.of(SessionSummarizerStage.TIER_KEY, SessionSummarizerStage.TIER_L1),
            T0);
    var s2 =
        MemoryRecord.create(
            "l1-b",
            SCOPE,
            MemoryType.SEMANTIC,
            "Session s2 observations covering: dark mode.",
            Map.of(SessionSummarizerStage.TIER_KEY, SessionSummarizerStage.TIER_L1),
            T0);
    var generation = new Generation(SCOPE, List.of(s1, s2), java.util.Optional.empty());

    var stage = DreamStages.of(CLOCK).crossSessionAbstractor();
    var changes = stage.propose(generation, List.of());

    assertThat(changes).hasSize(1);
    var record = changes.getFirst().record().get();
    assertThat(record.metadata().get(SessionSummarizerStage.TIER_KEY))
        .isEqualTo(CrossSessionAbstractorStage.TIER_L2);
    assertThat(record.content()).contains("Cross-session belief");
    assertThat(record.content()).contains("dark");
    assertThat(changes.getFirst().deliberation().stage()).isEqualTo("cross-session-abstractor");
  }

  @Test
  void l2AbstractionContainsNoVerbatimL0Text() {
    var l0Verbatim = "user likes dark mode absolutely";
    var s1 =
        MemoryRecord.create(
            "l1-a",
            SCOPE,
            MemoryType.SEMANTIC,
            "Session s1 observations covering: " + l0Verbatim + ".",
            Map.of(SessionSummarizerStage.TIER_KEY, SessionSummarizerStage.TIER_L1),
            T0);
    var s2 =
        MemoryRecord.create(
            "l1-b",
            SCOPE,
            MemoryType.SEMANTIC,
            "Session s2 observations covering: " + l0Verbatim + ".",
            Map.of(SessionSummarizerStage.TIER_KEY, SessionSummarizerStage.TIER_L1),
            T0);
    var generation = new Generation(SCOPE, List.of(s1, s2), java.util.Optional.empty());

    var stage = DreamStages.of(CLOCK).crossSessionAbstractor();
    var changes = stage.propose(generation, List.of());

    assertThat(changes).hasSize(1);
    var abstraction = changes.getFirst().record().get().content();
    // The L2 abstraction must NOT contain the verbatim L0 observation text.
    assertThat(abstraction).doesNotContain(l0Verbatim);
    assertThat(abstraction).contains("Cross-session belief");
  }

  @Test
  void crossSessionAbstractorRequiresAtLeastTwoSummaries() {
    var s1 =
        MemoryRecord.create(
            "l1-a",
            SCOPE,
            MemoryType.SEMANTIC,
            "Session s1 observations covering: dark mode.",
            Map.of(SessionSummarizerStage.TIER_KEY, SessionSummarizerStage.TIER_L1),
            T0);
    var generation = new Generation(SCOPE, List.of(s1), java.util.Optional.empty());

    var stage = DreamStages.of(CLOCK).crossSessionAbstractor();
    var changes = stage.propose(generation, List.of());

    assertThat(changes).isEmpty();
  }

  @Test
  void crossSessionAbstractorSkipsNonL1Records() {
    var r1 = MemoryRecord.create("a", SCOPE, MemoryType.EPISODIC, "raw observation", Map.of(), T0);
    var generation = new Generation(SCOPE, List.of(r1), java.util.Optional.empty());

    var stage = DreamStages.of(CLOCK).crossSessionAbstractor();
    var changes = stage.propose(generation, List.of());

    assertThat(changes).isEmpty();
  }

  @Test
  void crossSessionAbstractorSkipsSupersededSummaries() {
    var s1 =
        MemoryRecord.create(
            "l1-a",
            SCOPE,
            MemoryType.SEMANTIC,
            "Session s1 observations covering: dark mode.",
            Map.of(SessionSummarizerStage.TIER_KEY, SessionSummarizerStage.TIER_L1),
            T0);
    var s2 =
        MemoryRecord.create(
            "l1-b",
            SCOPE,
            MemoryType.SEMANTIC,
            "Session s2 observations covering: dark mode.",
            Map.of(SessionSummarizerStage.TIER_KEY, SessionSummarizerStage.TIER_L1),
            T0);
    var s2superseded = s2.withValidity(s2.validity().supersede(T1));
    var generation = new Generation(SCOPE, List.of(s1, s2superseded), java.util.Optional.empty());

    var stage = DreamStages.of(CLOCK).crossSessionAbstractor();
    var changes = stage.propose(generation, List.of());

    assertThat(changes).isEmpty(); // only one current L1 summary remains
  }

  // ------------------------------------------------------------------- archival forgetting

  @Test
  void archivalForgettingInvalidatesOldUnaccessedL0Observations() {
    var old =
        MemoryRecord.create("a", SCOPE, MemoryType.EPISODIC, "forgotten fact", Map.of(), T_OLD);
    var generation = new Generation(SCOPE, List.of(old), java.util.Optional.empty());

    var stage = DreamStages.of(CLOCK).archivalForgetting(Duration.ofDays(1));
    var changes = stage.propose(generation, List.of());

    assertThat(changes).hasSize(1);
    assertThat(changes.getFirst().operation()).isEqualTo(Change.Operation.INVALIDATE);
    assertThat(changes.getFirst().target()).hasValue("a");
    assertThat(changes.getFirst().deliberation().stage()).isEqualTo("archival-forgetting");
  }

  @Test
  void archivalForgettingProtectsAccessedL0() {
    var accessed = old.withAccess(Instant.parse("2026-03-15T00:00:00Z"));
    var generation = new Generation(SCOPE, List.of(accessed), java.util.Optional.empty());

    var stage = DreamStages.of(CLOCK).archivalForgetting(Duration.ofDays(1));
    var changes = stage.propose(generation, List.of());

    assertThat(changes).isEmpty();
  }

  @Test
  void archivalForgettingProtectsL1AndL2Tiers() {
    var l1 =
        MemoryRecord.create(
            "l1",
            SCOPE,
            MemoryType.SEMANTIC,
            "summary",
            Map.of(SessionSummarizerStage.TIER_KEY, SessionSummarizerStage.TIER_L1),
            T_OLD);
    var l2 =
        MemoryRecord.create(
            "l2",
            SCOPE,
            MemoryType.SEMANTIC,
            "abstraction",
            Map.of(SessionSummarizerStage.TIER_KEY, CrossSessionAbstractorStage.TIER_L2),
            T_OLD);
    var generation = new Generation(SCOPE, List.of(l1, l2), java.util.Optional.empty());

    var stage = DreamStages.of(CLOCK).archivalForgetting(Duration.ofDays(1));
    var changes = stage.propose(generation, List.of());

    assertThat(changes).isEmpty();
  }

  @Test
  void archivalForgettingProducesNothingWhenAgeBelowThreshold() {
    var recent = MemoryRecord.create("a", SCOPE, MemoryType.EPISODIC, "fresh", Map.of(), T0);
    var generation = new Generation(SCOPE, List.of(recent), java.util.Optional.empty());

    var stage = DreamStages.of(CLOCK).archivalForgetting(Duration.ofDays(365));
    var changes = stage.propose(generation, List.of());

    assertThat(changes).isEmpty();
  }

  @Test
  void archivalForgettingInvalidatesOnlyWhenBothAgeAndAccessConditionMet() {
    var oldAccessed =
        MemoryRecord.create("a", SCOPE, MemoryType.EPISODIC, "old but accessed", Map.of(), T_OLD)
            .withAccess(T0);
    var oldUnaccessed =
        MemoryRecord.create("b", SCOPE, MemoryType.EPISODIC, "old unaccessed", Map.of(), T_OLD);
    var generation =
        new Generation(SCOPE, List.of(oldAccessed, oldUnaccessed), java.util.Optional.empty());

    var stage = DreamStages.of(CLOCK).archivalForgetting(Duration.ofDays(1));
    var changes = stage.propose(generation, List.of());

    assertThat(changes).hasSize(1);
    assertThat(changes.getFirst().target()).hasValue("b");
  }

  // ------------------------------------------------------------------- full pipeline

  @Test
  void tieredPipelineComposesThroughStagedDream() {
    // L0 observations + pre-existing L1 summaries so the L2 abstractor has input
    var r1 =
        MemoryRecord.create("a", SCOPE, MemoryType.EPISODIC, "user likes dark mode", Map.of(), T0);
    var r2 =
        MemoryRecord.create("b", SCOPE, MemoryType.EPISODIC, "user likes dark mode", Map.of(), T1);
    var r3 =
        MemoryRecord.create("c", SCOPE, MemoryType.EPISODIC, "stale unaccessed", Map.of(), T_OLD);
    var l1a =
        MemoryRecord.create(
            "l1-s1",
            SCOPE,
            MemoryType.SEMANTIC,
            "Session s1 observations covering: dark mode.",
            Map.of(SessionSummarizerStage.TIER_KEY, SessionSummarizerStage.TIER_L1),
            T0);
    var l1b =
        MemoryRecord.create(
            "l1-s2",
            SCOPE,
            MemoryType.SEMANTIC,
            "Session s2 observations covering: dark mode.",
            Map.of(SessionSummarizerStage.TIER_KEY, SessionSummarizerStage.TIER_L1),
            T0);
    var generation =
        new Generation(SCOPE, List.of(r1, r2, r3, l1a, l1b), java.util.Optional.empty());

    // Transcript must contain exact L0 text for sessionSummarizer to match
    var t1 = new Transcript("s1", List.of(MemoryMessage.user("user likes dark mode", T0)));

    var stages =
        List.of(
            DreamStages.of(CLOCK).duplicateMerge(),
            DreamStages.of(CLOCK).sessionSummarizer(),
            DreamStages.of(CLOCK).crossSessionAbstractor(),
            DreamStages.of(CLOCK).archivalForgetting(Duration.ofDays(1)));
    var dream = Dream.staged(CLOCK, stages);
    var proposal = dream.propose(SCOPE, generation, List.of(t1));

    assertThat(proposal.changes()).isNotEmpty();
    var stageNames =
        proposal.changes().stream().map(c -> c.deliberation().stage()).distinct().toList();
    assertThat(stageNames)
        .contains(
            "duplicate-merge",
            "session-summarizer",
            "cross-session-abstractor",
            "archival-forgetting");

    // Verify L2 abstraction exists and contains no verbatim L0 text
    var l2 =
        proposal.changes().stream()
            .filter(c -> c.operation() == Change.Operation.ADD)
            .map(c -> c.record().get())
            .filter(
                r ->
                    CrossSessionAbstractorStage.TIER_L2.equals(
                        r.metadata().get(SessionSummarizerStage.TIER_KEY)))
            .findFirst();
    assertThat(l2).isPresent();
    assertThat(l2.get().content()).doesNotContain("user likes dark mode");
  }

  @Test
  void tieredPipelinePreservesHigherTiersWhenForgettingRuns() {
    var l1 =
        MemoryRecord.create(
            "l1",
            SCOPE,
            MemoryType.SEMANTIC,
            "Session summary",
            Map.of(SessionSummarizerStage.TIER_KEY, SessionSummarizerStage.TIER_L1),
            T_OLD);
    var l2 =
        MemoryRecord.create(
            "l2",
            SCOPE,
            MemoryType.SEMANTIC,
            "Abstraction",
            Map.of(SessionSummarizerStage.TIER_KEY, CrossSessionAbstractorStage.TIER_L2),
            T_OLD);
    var generation = new Generation(SCOPE, List.of(l1, l2), java.util.Optional.empty());

    var stages = List.of(DreamStages.of(CLOCK).archivalForgetting(Duration.ofDays(1)));
    var dream = Dream.staged(CLOCK, stages);
    var proposal = dream.propose(SCOPE, generation, List.of());

    // No changes: L1 and L2 are protected from archival
    assertThat(proposal.changes()).isEmpty();
  }

  // ------------------------------------------------------------------- helpers

  private static final MemoryRecord old =
      MemoryRecord.create("old", SCOPE, MemoryType.EPISODIC, "aged out", Map.of(), T_OLD);
}
