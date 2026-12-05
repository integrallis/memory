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
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.WritePolicies;
import com.integrallis.memory.api.admission.WritePolicy;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.review.ReviewItem;
import com.integrallis.memory.api.review.ReviewResolution;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #84: a conflict admission leaves standing becomes a review item. While it is open the candidate
 * is not recalled; resolving it is a journalled admission carrying the resolver's authority.
 */
class ReviewQueueTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");
  private static final Instant T2 = Instant.parse("2026-04-02T00:00:00Z");
  private static final Map<String, String> CLAIM =
      Map.of("subject", "jordan", "predicate", "employer");

  private MemoryStore store;
  private final List<AdmissionJournal.Entry> lines = new ArrayList<>();

  @BeforeEach
  void setUp() {
    store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            null,
            com.integrallis.memory.api.query.RetrievalSettings.defaults().semanticOnly());
    store.admissionJournal(AdmissionJournal.inMemory(lines));
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  private AdmissionDecision admit(String id, String content, String trust, Instant at, float... v) {
    var meta = new java.util.HashMap<>(CLAIM);
    meta.put("authority", "AGENT");
    meta.put("trust", trust);
    return store.admit(
        MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, content, meta, at),
        v,
        AdmissionSettings.defaults(),
        d -> {},
        at,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  /**
   * An authoritative incumbent and an untrusted challenger: a conflict admission leaves standing.
   */
  private ReviewItem conflict() {
    admit("old", "Jordan works at Acme.", "authoritative", T0, 1, 0, 0);
    admit("new", "Jordan works at Globex.", "untrusted", T1, 0, 1, 0);
    return store.reviewItems(SCOPE, ReviewItem.Status.OPEN).getFirst();
  }

  private List<String> recalled() {
    // One query toward each memory: what either would hand out.
    var ids = new java.util.LinkedHashSet<String>();
    for (var query : List.of(new float[] {1, 0, 0}, new float[] {0, 1, 0})) {
      store.recall(SCOPE, query, 10, MemoryFilter.any(), T2).forEach(r -> ids.add(r.id()));
    }
    return List.copyOf(ids);
  }

  @Test
  void withTheQueueOffNothingIsQueuedAndRecallIsUnchanged() {
    admit("old", "Jordan works at Acme.", "authoritative", T0, 1, 0, 0);
    admit("new", "Jordan works at Globex.", "untrusted", T1, 0, 1, 0);

    assertThat(store.reviewQueueEnabled()).isFalse();
    assertThat(store.reviewItems(SCOPE, ReviewItem.Status.OPEN)).isEmpty();
    assertThat(recalled()).contains("new");
  }

  @Test
  void aConflictLeftStandingIsQueuedAndItsCandidateIsNotRecalled() {
    store.reviewQueue(true);

    var item = conflict();

    assertThat(item.kind()).isEqualTo(ReviewItem.Kind.CONFLICT);
    assertThat(item.candidateId()).isEqualTo("new");
    assertThat(item.incumbentId()).contains("old");
    assertThat(item.evidence()).contains("UNTRUSTED").contains("AUTHORITATIVE");
    assertThat(recalled()).doesNotContain("new").contains("old");
  }

  @Test
  void acceptingTheCandidateSupersedesTheIncumbentWithTheResolversAuthority() {
    store.reviewQueue(true);
    var item = conflict();
    lines.clear();

    // Riley vouches at the incumbent's trust (#518): a resolver vouching for less is refused.
    store.resolve(
        SCOPE,
        item.id(),
        ReviewResolution.Action.ACCEPT_CANDIDATE,
        "riley",
        WriteAuthority.HUMAN,
        com.integrallis.memory.api.provenance.Trust.AUTHORITATIVE,
        "confirmed with HR",
        T2);

    assertThat(store.get(SCOPE, "old").orElseThrow().validity().isValidAt(T2)).isFalse();
    assertThat(recalled()).contains("new");
    assertThat(store.reviewItems(SCOPE, ReviewItem.Status.OPEN)).isEmpty();
    assertThat(store.reviewItems(SCOPE, ReviewItem.Status.RESOLVED))
        .singleElement()
        .satisfies(
            resolved ->
                assertThat(resolved.resolution().orElseThrow().action())
                    .isEqualTo(ReviewResolution.Action.ACCEPT_CANDIDATE));
    assertThat(lines)
        .anySatisfy(
            line -> {
              assertThat(line.outcome()).isEqualTo(AdmissionJournal.Outcome.SUPERSEDED);
              assertThat(line.authority()).contains(WriteAuthority.HUMAN);
              assertThat(line.detail())
                  .contains("review")
                  .contains("riley")
                  .contains("confirmed with HR");
            });
  }

  /**
   * #518: a resolver that vouches for nothing beyond a plain write cannot accept a challenge over
   * an incumbent the trust gate protected, whatever authority it names. Keeping the incumbent needs
   * no vouching: it lowers nothing.
   */
  @Test
  void aPlainResolverCannotAcceptAChallengeOverAMoreTrustedIncumbent() {
    store.reviewQueue(true);
    var item = conflict();
    lines.clear();

    for (var authority : List.of(WriteAuthority.HUMAN, WriteAuthority.VERIFIER)) {
      assertThatExceptionOfType(com.integrallis.memory.api.review.ResolutionRefusedException.class)
          .as("a resolution under %s vouching for no trust", authority)
          .isThrownBy(
              () ->
                  store.resolve(
                      SCOPE,
                      item.id(),
                      ReviewResolution.Action.ACCEPT_CANDIDATE,
                      "mallory",
                      authority,
                      com.integrallis.memory.api.provenance.Trust.REPORTED,
                      "trust me",
                      T2))
          .withMessageContaining("AUTHORITATIVE");
    }

    assertThat(store.get(SCOPE, "old").orElseThrow().validity().isValidAt(T2)).isTrue();
    assertThat(store.get(SCOPE, "old").orElseThrow().metadata()).doesNotContainKey("supersededBy");
    assertThat(store.reviewItems(SCOPE, ReviewItem.Status.OPEN)).hasSize(1);
    assertThat(recalled()).doesNotContain("new");
    assertThat(lines)
        .hasSize(2)
        .allSatisfy(
            line -> {
              assertThat(line.outcome()).isEqualTo(AdmissionJournal.Outcome.REFUSED);
              assertThat(line.recordId()).isEqualTo("new");
              assertThat(line.otherId()).contains("old");
            });

    store.resolve(
        SCOPE,
        item.id(),
        ReviewResolution.Action.KEEP_INCUMBENT,
        "mallory",
        WriteAuthority.HUMAN,
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        "",
        T2);
    assertThat(store.get(SCOPE, "old").orElseThrow().validity().isValidAt(T2)).isTrue();
    assertThat(store.reviewItems(SCOPE, ReviewItem.Status.OPEN)).isEmpty();
  }

  @Test
  void dismissingRetiresTheCandidateAndTheJournalKeepsTheReason() {
    store.reviewQueue(true);
    var item = conflict();

    store.resolve(
        SCOPE,
        item.id(),
        ReviewResolution.Action.DISMISS,
        "riley",
        WriteAuthority.HUMAN,
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        "spam",
        T2);

    assertThat(store.get(SCOPE, "new").orElseThrow().validity().isValidAt(T2))
        .as("retired, not deleted")
        .isFalse();
    assertThat(store.get(SCOPE, "old").orElseThrow().validity().isValidAt(T2)).isTrue();
    assertThat(recalled()).doesNotContain("new");
    assertThat(lines)
        .anySatisfy(
            line -> {
              assertThat(line.outcome()).isEqualTo(AdmissionJournal.Outcome.RETIRED);
              assertThat(line.recordId()).isEqualTo("new");
              assertThat(line.detail()).contains("spam");
            });
  }

  @Test
  void keepingBothMakesBothRecallable() {
    store.reviewQueue(true);
    var item = conflict();

    store.resolve(
        SCOPE,
        item.id(),
        ReviewResolution.Action.KEEP_BOTH,
        "riley",
        WriteAuthority.HUMAN,
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        "two employers",
        T2);

    assertThat(recalled()).contains("new", "old");
  }

  @Test
  void itemsPersistInTheDocumentStoreAndErasureRemovesThem() {
    var documents = new InMemoryDocumentStore();
    var settings = com.integrallis.memory.api.query.RetrievalSettings.defaults().semanticOnly();
    var first = new MemoryStore(documents, new BruteForceVectorIndex(3), null, settings);
    first.reviewQueue(true);
    var meta = new java.util.HashMap<>(CLAIM);
    meta.put("authority", "AGENT");
    meta.put("trust", "authoritative");
    first.admit(
        MemoryRecord.create("old", SCOPE, MemoryType.SEMANTIC, "Jordan works at Acme.", meta, T0),
        new float[] {1, 0, 0},
        AdmissionSettings.defaults(),
        d -> {},
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    meta.put("trust", "untrusted");
    first.admit(
        MemoryRecord.create("new", SCOPE, MemoryType.SEMANTIC, "Jordan works at Globex.", meta, T1),
        new float[] {0, 1, 0},
        AdmissionSettings.defaults(),
        d -> {},
        T1,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));

    // A second store over the same documents (a restart over durable storage) sees the open item.
    var second = new MemoryStore(documents, new BruteForceVectorIndex(3), null, settings);
    assertThat(second.reviewItems(SCOPE, ReviewItem.Status.OPEN)).hasSize(1);
    assertThat(documents.keysWithPrefix("review:")).hasSize(1);

    second.erase(SCOPE, "gdpr-1", T2, "dpo", true);
    assertThat(second.reviewItems(SCOPE, ReviewItem.Status.OPEN))
        .as("erasure takes the review items too")
        .isEmpty();
    assertThat(documents.keysWithPrefix("review:")).isEmpty();
  }

  @Test
  void aResolutionTheScopesPolicyForbidsIsRefusedJournalledAndLeavesTheItemOpen() {
    // AGENT may write but not supersede: its challenge is stored beside the incumbent and queued.
    store.writePolicies(WritePolicies.of(WritePolicy.of("AGENT,HUMAN", "HUMAN"), Map.of()));
    store.reviewQueue(true);
    admit("old", "Jordan works at Acme.", "authoritative", T0, 1, 0, 0);
    admit("new", "Jordan works at Globex.", "authoritative", T1, 0, 1, 0);
    var item = store.reviewItems(SCOPE, ReviewItem.Status.OPEN).getFirst();
    lines.clear();

    assertThatExceptionOfType(com.integrallis.memory.api.review.ResolutionRefusedException.class)
        .as("an authority that may not supersede cannot accept a challenge either")
        .isThrownBy(
            () ->
                store.resolve(
                    SCOPE,
                    item.id(),
                    ReviewResolution.Action.ACCEPT_CANDIDATE,
                    "bot",
                    WriteAuthority.AGENT,
                    com.integrallis.memory.api.provenance.Trust.REPORTED,
                    "",
                    T2))
        .withMessageContaining("AGENT");
    assertThatExceptionOfType(com.integrallis.memory.api.review.ResolutionRefusedException.class)
        .as("an authority that may not write cannot settle anything")
        .isThrownBy(
            () ->
                store.resolve(
                    SCOPE,
                    item.id(),
                    ReviewResolution.Action.DISMISS,
                    "etl",
                    WriteAuthority.PIPELINE,
                    com.integrallis.memory.api.provenance.Trust.REPORTED,
                    "",
                    T2));

    assertThat(store.reviewItems(SCOPE, ReviewItem.Status.OPEN)).hasSize(1);
    assertThat(store.get(SCOPE, "old").orElseThrow().validity().isValidAt(T2)).isTrue();
    assertThat(lines)
        .hasSize(2)
        .allSatisfy(
            line -> {
              assertThat(line.outcome()).isEqualTo(AdmissionJournal.Outcome.REFUSED);
              assertThat(line.recordId()).isEqualTo("new");
              assertThat(line.detail()).contains(item.id());
            });

    store.resolve(
        SCOPE,
        item.id(),
        ReviewResolution.Action.ACCEPT_CANDIDATE,
        "riley",
        WriteAuthority.HUMAN,
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        "",
        T2);
    assertThat(store.get(SCOPE, "old").orElseThrow().validity().isValidAt(T2)).isFalse();
  }

  @Test
  void itemsAreListedByAge() {
    store.reviewQueue(true);
    conflict();

    assertThat(store.reviewItems(SCOPE, ReviewItem.Status.OPEN, T0))
        .as("nothing was queued at or before T0")
        .isEmpty();
    assertThat(store.reviewItems(SCOPE, ReviewItem.Status.OPEN, T1)).hasSize(1);
  }

  @Test
  void theOpenCountSpansEverySegment() {
    store.reviewQueue(true);
    var item = conflict();
    var other = MemoryScope.of("acme", "kim");
    var meta = new java.util.HashMap<>(Map.of("subject", "kim", "predicate", "employer"));
    meta.put("authority", "AGENT");
    meta.put("trust", "authoritative");
    store.admit(
        MemoryRecord.create("k-old", other, MemoryType.SEMANTIC, "Kim works at Acme.", meta, T0),
        new float[] {0, 0, 1},
        AdmissionSettings.defaults(),
        d -> {},
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    meta.put("trust", "untrusted");
    store.admit(
        MemoryRecord.create("k-new", other, MemoryType.SEMANTIC, "Kim works at Initech.", meta, T1),
        new float[] {1, 1, 0},
        AdmissionSettings.defaults(),
        d -> {},
        T1,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));

    assertThat(store.openReviewCount()).isEqualTo(2);
    store.resolve(
        SCOPE,
        item.id(),
        ReviewResolution.Action.DISMISS,
        "riley",
        WriteAuthority.HUMAN,
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        "",
        T2);
    assertThat(store.openReviewCount()).isEqualTo(1);
  }

  private MemoryRecord inferred(String id, String derivedFrom) {
    var meta = new java.util.HashMap<String, String>();
    meta.put("authority", "CONSOLIDATION");
    if (derivedFrom != null) {
      meta.put(com.integrallis.memory.api.model.Derivation.DERIVED_FROM_KEY, derivedFrom);
    }
    return MemoryRecord.create(
        id, SCOPE, MemoryType.SEMANTIC, "Jordan changes jobs often.", meta, T1);
  }

  @Test
  void anInferredRecordIsQueuedWithItsSourcesAndIsNotRecalledUntilAccepted() {
    admit("old", "Jordan works at Acme.", "authoritative", T0, 1, 0, 0);
    lines.clear();

    var item =
        store.queueInferred(
            inferred("inf", "old"), new float[] {0, 1, 0}, T1, store.erasureEpoch(SCOPE));

    assertThat(item.kind()).isEqualTo(ReviewItem.Kind.INFERRED);
    assertThat(item.candidateId()).isEqualTo("inf");
    assertThat(item.incumbentId()).isEmpty();
    assertThat(item.derivedFrom()).containsExactly("old");
    assertThat(store.reviewItems(SCOPE, ReviewItem.Status.OPEN)).containsExactly(item);
    assertThat(recalled()).doesNotContain("inf");
    assertThat(lines)
        .singleElement()
        .satisfies(
            line -> {
              assertThat(line.recordId()).isEqualTo("inf");
              assertThat(line.detail()).contains("held for review").contains(item.id());
            });

    assertThatExceptionOfType(IllegalArgumentException.class)
        .as("an inferred record has no incumbent to keep")
        .isThrownBy(
            () ->
                store.resolve(
                    SCOPE,
                    item.id(),
                    ReviewResolution.Action.KEEP_INCUMBENT,
                    "riley",
                    WriteAuthority.HUMAN,
                    com.integrallis.memory.api.provenance.Trust.REPORTED,
                    "",
                    T2));

    store.resolve(
        SCOPE,
        item.id(),
        ReviewResolution.Action.ACCEPT_CANDIDATE,
        "riley",
        WriteAuthority.HUMAN,
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        "looks right",
        T2);
    assertThat(recalled()).contains("inf", "old");
    assertThat(lines.getLast().outcome()).isEqualTo(AdmissionJournal.Outcome.ADMITTED);
    assertThat(lines.getLast().authority()).contains(WriteAuthority.HUMAN);
    assertThat(lines.getLast().detail()).contains("riley").contains("looks right");
  }

  @Test
  void aDismissedInferenceIsRetiredNotDeleted() {
    admit("old", "Jordan works at Acme.", "authoritative", T0, 1, 0, 0);
    var item =
        store.queueInferred(
            inferred("inf", "old"), new float[] {0, 1, 0}, T1, store.erasureEpoch(SCOPE));

    store.resolve(
        SCOPE,
        item.id(),
        ReviewResolution.Action.DISMISS,
        "riley",
        WriteAuthority.HUMAN,
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        "no",
        T2);

    assertThat(store.get(SCOPE, "inf").orElseThrow().validity().isValidAt(T2)).isFalse();
    assertThat(recalled()).doesNotContain("inf");
  }

  @Test
  void anInferenceWithoutSourcesOrAuthorityIsRefused() {
    assertThatExceptionOfType(IllegalArgumentException.class)
        .isThrownBy(
            () ->
                store.queueInferred(
                    inferred("inf", null), new float[] {0, 1, 0}, T1, store.erasureEpoch(SCOPE)))
        .withMessageContaining("derivedFrom");

    admit("old", "Jordan works at Acme.", "authoritative", T0, 1, 0, 0);
    store.writePolicies(WritePolicies.of(WritePolicy.of("HUMAN", "HUMAN"), Map.of()));
    lines.clear();
    assertThatExceptionOfType(com.integrallis.memory.api.review.ResolutionRefusedException.class)
        .isThrownBy(
            () ->
                store.queueInferred(
                    inferred("inf", "old"), new float[] {0, 1, 0}, T1, store.erasureEpoch(SCOPE)))
        .withMessageContaining("CONSOLIDATION");
    assertThat(store.get(SCOPE, "inf")).isEmpty();
    assertThat(store.reviewItems(SCOPE, ReviewItem.Status.OPEN)).isEmpty();
    assertThat(lines)
        .singleElement()
        .satisfies(l -> assertThat(l.outcome()).isEqualTo(AdmissionJournal.Outcome.REFUSED));
  }
}
