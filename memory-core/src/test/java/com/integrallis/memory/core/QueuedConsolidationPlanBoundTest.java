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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.inference.PredicateEquivalence;
import com.integrallis.memory.api.inference.PredicateVocabulary;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.review.ReviewItem;
import com.integrallis.memory.api.review.ReviewResolution;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #614 item 3: plans queued for review are held in memory, so their number per segment is bounded
 * ({@link MemoryStore#QUEUED_PLANS_PER_SEGMENT}). Queueing one more drops the oldest held plan of
 * that segment and closes its review item as dismissed, saying why, as dreaming does for the
 * proposals over its retention bound; another segment's plans are untouched.
 */
class QueuedConsolidationPlanBoundTest {

  private static final MemoryScope ATLAS = MemoryScope.of("acme", "atlas");
  private static final MemoryScope BOREAS = MemoryScope.of("acme", "boreas");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-02-01T00:00:00Z");
  private static final Instant NOW = Instant.parse("2026-06-01T00:00:00Z");

  private static final PredicateEquivalence SIGNAL =
      PredicateEquivalence.fromVocabulary(
          PredicateVocabulary.of(
              Map.of(
                  "location", PredicateVocabulary.Term.of("location"),
                  "located-in", PredicateVocabulary.Term.of("location"))));

  private MemoryStore store;
  private int vector;

  @BeforeEach
  void setUp() {
    store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(8),
            null,
            RetrievalSettings.defaults().semanticOnly());
    seed(ATLAS);
    seed(BOREAS);
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  private void seed(MemoryScope scope) {
    claim(scope, "asia", "bengaluru", "location", "Bengaluru is in Asia.", T0);
    claim(scope, "oceania", "bengaluru", "located-in", "Bengaluru is in Oceania.", T1);
  }

  private void claim(
      MemoryScope scope, String id, String subject, String predicate, String text, Instant at) {
    var embedding = new float[8];
    embedding[vector++ % 8] = 1f;
    store.admit(
        MemoryRecord.create(
            id,
            scope,
            MemoryType.SEMANTIC,
            text,
            Map.of("subject", subject, "predicate", predicate),
            at),
        embedding,
        AdmissionSettings.defaults(),
        d -> {},
        at,
        MemoryStore.CandidateAccess.system("test: writes the engine directly"));
  }

  /** Queues a plan whose signal label makes its id distinct, at {@code NOW} plus {@code i} s. */
  private ReviewItem queue(MemoryScope scope, int i) {
    var plan = store.proposePredicateConsolidation(scope, SIGNAL, "vocabulary #" + i);
    assertThat(plan.isEmpty()).isFalse();
    return store.queuePredicateConsolidation(plan, NOW.plusSeconds(i));
  }

  private java.util.List<ReviewItem> openPlans(MemoryScope scope) {
    return store.reviewItems(scope, ReviewItem.Status.OPEN).stream()
        .filter(i -> i.kind() == ReviewItem.Kind.PREDICATE_CONSOLIDATION)
        .toList();
  }

  @Test
  void queueingPastTheBoundDropsTheOldestPlanOfThatSegment() {
    var bound = MemoryStore.QUEUED_PLANS_PER_SEGMENT;
    var other = queue(BOREAS, 0);
    var first = queue(ATLAS, 1);
    var second = queue(ATLAS, 2);
    for (int i = 3; i <= bound + 2; i++) {
      queue(ATLAS, i);
    }

    assertThat(openPlans(ATLAS)).hasSize(bound);
    assertThat(store.queuedPlansHeld(ATLAS)).isEqualTo(bound);
    for (var dropped : java.util.List.of(first, second)) {
      var closed = store.reviewItem(ATLAS, dropped.id()).orElseThrow();
      assertThat(closed.status()).isNotEqualTo(ReviewItem.Status.OPEN);
      assertThat(closed.resolution().orElseThrow().action())
          .isEqualTo(ReviewResolution.Action.DISMISS);
      assertThat(closed.resolution().orElseThrow().reason())
          .contains("more than " + bound + " plans");
      assertThatThrownBy(
              () ->
                  store.resolvePredicateConsolidation(
                      ATLAS,
                      dropped.id(),
                      ReviewResolution.Action.ACCEPT_CANDIDATE,
                      "dana",
                      WriteAuthority.HUMAN,
                      null,
                      NOW.plusSeconds(1000)))
          .isInstanceOf(java.util.NoSuchElementException.class);
    }

    // Another segment's plan is neither dropped nor counted.
    assertThat(openPlans(BOREAS)).extracting(ReviewItem::id).containsExactly(other.id());
    assertThat(store.queuedPlansHeld(BOREAS)).isEqualTo(1);
  }

  /**
   * Review of #643: queued at one instant, the plans are dropped in the order they were queued, not
   * by their random item ids, so the plan just queued is never the one dropped.
   */
  @Test
  void atOneInstantTheOldestQueuedIsDroppedAndNeverTheOneJustQueued() {
    var bound = MemoryStore.QUEUED_PLANS_PER_SEGMENT;
    var queued = new java.util.ArrayList<ReviewItem>();
    for (int i = 0; i < bound + 5; i++) {
      var plan = store.proposePredicateConsolidation(ATLAS, SIGNAL, "same instant #" + i);
      queued.add(store.queuePredicateConsolidation(plan, NOW));
      var justQueued = queued.getLast();
      assertThat(store.reviewItem(ATLAS, justQueued.id()).orElseThrow().status())
          .as("plan %d, just queued", i)
          .isEqualTo(ReviewItem.Status.OPEN);
    }
    assertThat(openPlans(ATLAS))
        .extracting(ReviewItem::id)
        .containsExactlyInAnyOrderElementsOf(
            queued.subList(5, queued.size()).stream().map(ReviewItem::id).toList());
  }

  @Test
  void anotherSegmentIsUntouched() {
    var other = queue(BOREAS, 0);
    for (int i = 1; i <= MemoryStore.QUEUED_PLANS_PER_SEGMENT + 2; i++) {
      queue(ATLAS, i);
    }
    assertThat(openPlans(BOREAS)).extracting(ReviewItem::id).containsExactly(other.id());
    assertThat(store.queuedPlansHeld(BOREAS)).isEqualTo(1);
  }
}
