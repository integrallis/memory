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

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.admission.AdmissionJournal.Outcome;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.api.temporal.TemporalValidity;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #125: exact dedup at admission asks whether the store already holds this reading, and a closed
 * reading holds it only for the window it was valid in. A verbatim reassertion of a retracted,
 * expired or superseded fact, valid from after that window ended, is new information and is stored
 * as a new reading. A verbatim duplicate of an open reading, or a re-send of the closed reading
 * itself (valid from inside its own window), is still a duplicate.
 */
class ClosedReadingDedupTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");
  private static final Instant T2 = Instant.parse("2026-05-01T00:00:00Z");
  private static final float[] VECTOR = {1, 0, 0};
  private static final String FACT = "Jordan prefers email.";

  private MemoryStore store;
  private final List<AdmissionJournal.Entry> lines = new ArrayList<>();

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

  private static MemoryRecord fact(String id, Instant validFrom) {
    return MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, FACT, Map.of(), validFrom);
  }

  private static MemoryRecord claim(String id, String city, Instant validFrom) {
    return MemoryRecord.create(
        id,
        SCOPE,
        MemoryType.SEMANTIC,
        "Jordan lives in " + city + ".",
        Map.of("subject", "jordan", "predicate", "lives-in"),
        validFrom);
  }

  private AdmissionDecision admit(MemoryRecord candidate, Instant now) {
    // Semantic dedup off isolates the exact stage: every fixture shares one vector, so a stored
    // reassertion would otherwise be reported as a near-duplicate of the closed reading.
    return store.admit(
        candidate, VECTOR, AdmissionSettings.defaults().withoutSemanticDedup(), d -> {}, now);
  }

  private void close(String id, InvalidationReason reason) {
    store.invalidate(SCOPE, id, InvalidationClaim.of(T1, reason, "riley", T1));
  }

  private List<String> recalled(Instant now) {
    return store.recall(SCOPE, VECTOR, 10, MemoryFilter.any(), now).stream()
        .map(MemoryRecord::id)
        .toList();
  }

  private AdmissionJournal.Entry lastLine() {
    return lines.getLast();
  }

  @Test
  void aVerbatimReassertionOfARetractedFactIsStoredAsANewReading() {
    admit(fact("m1", T0), T0);
    close("m1", InvalidationReason.RETRACTED);

    var decision = admit(fact("m2", T2), T2);

    assertThat(decision).isInstanceOf(AdmissionDecision.Admitted.class);
    assertThat(store.get(SCOPE, "m2").orElseThrow().validity().isOpenValidity()).isTrue();
    assertThat(recalled(T2)).containsExactly("m2");
    // The closed reading is not reopened: it stays bounded where the retraction put it.
    assertThat(store.get(SCOPE, "m1").orElseThrow().validity().validTo()).isEqualTo(T1);
    // And the journal says this was a reassertion, not content never seen before.
    assertThat(lastLine().outcome()).isEqualTo(Outcome.ADMITTED);
    assertThat(lastLine().detail()).contains("reasserts closed reading m1");
  }

  @Test
  void aVerbatimReassertionAfterExpiryIsStored() {
    admit(fact("m1", T0), T0);
    close("m1", InvalidationReason.EXPIRED);

    assertThat(admit(fact("m2", T2), T2)).isInstanceOf(AdmissionDecision.Admitted.class);
    assertThat(recalled(T2)).containsExactly("m2");
  }

  @Test
  void aVerbatimDuplicateOfAnOpenReadingIsStillADuplicate() {
    admit(fact("m1", T0), T0);

    var decision = admit(fact("m2", T2), T2);

    assertThat(decision).isInstanceOf(AdmissionDecision.ExactDuplicate.class);
    assertThat(((AdmissionDecision.ExactDuplicate) decision).existingId()).isEqualTo("m1");
    assertThat(store.get(SCOPE, "m2")).isEmpty();
    assertThat(lastLine().outcome()).isEqualTo(Outcome.EXACT_DUPLICATE);
  }

  @Test
  void reSendingTheClosedReadingInsideItsOwnWindowIsStillADuplicate() {
    admit(fact("m1", T0), T0);
    close("m1", InvalidationReason.EXPIRED);

    // Same content, valid from T0 again: the store already holds that this was true from T0 (to
    // T1). Re-ingesting the same source must not reopen a fact a later event closed.
    var decision = admit(fact("m2", T0), T2);

    assertThat(decision).isInstanceOf(AdmissionDecision.ExactDuplicate.class);
    assertThat(((AdmissionDecision.ExactDuplicate) decision).existingId()).isEqualTo("m1");
    assertThat(recalled(T2)).isEmpty();
  }

  @Test
  void aClaimSupersededByContradictionComesBackWhenReassertedVerbatim() {
    admit(claim("paris", "Paris", T0), T0);
    assertThat(admit(claim("berlin", "Berlin", T1), T1))
        .isInstanceOf(AdmissionDecision.Contradicts.class);

    var decision = admit(claim("paris-again", "Paris", T2), T2);

    // #26: closures are reversible by a later claim, including a word-for-word one. Exact dedup
    // never matched here (closing the incumbent wrote superseded_by into its metadata, which the
    // hash covers); this pins that the change to dedup leaves the claim path as it was.
    assertThat(decision).isInstanceOf(AdmissionDecision.Contradicts.class);
    assertThat(((AdmissionDecision.Contradicts) decision).invalidatedId()).isEqualTo("berlin");
    assertThat(recalled(T2)).containsExactly("paris-again");
  }

  @Test
  void aReSentEarlierClaimDoesNotReviveWhatALaterOneSuperseded() {
    admit(claim("paris", "Paris", T0), T0);
    admit(claim("berlin", "Berlin", T1), T1);

    var decision = admit(claim("paris-again", "Paris", T0), T2);

    // An earlier claim arriving late is history: stored, bounded where Berlin takes over.
    assertThat(decision).isInstanceOf(AdmissionDecision.Contradicts.class);
    assertThat(store.get(SCOPE, "paris-again").orElseThrow().validity().validTo()).isEqualTo(T1);
    assertThat(recalled(T2)).containsExactly("berlin");
  }

  @Test
  void aReadingNoLongerCurrentInTransactionTimeDoesNotBlockTheSameContent() {
    store.remember(fact("m1", T0).withValidity(new TemporalValidity(T0, Set.of(), T0, T1)), VECTOR);

    var decision = admit(fact("m2", T2), T2);

    assertThat(decision).isInstanceOf(AdmissionDecision.Admitted.class);
    assertThat(store.get(SCOPE, "m2")).isPresent();
  }
}
