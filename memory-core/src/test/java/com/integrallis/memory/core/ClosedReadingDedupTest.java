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
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Integration test for #125: exact dedup must not match closed readings.
 *
 * <p>A stored record with the same content hash is a duplicate only if it is current in transaction
 * time and either open or valid at the candidate's valid-from. A verbatim reassertion of a
 * retracted fact, valid from after the closure, must be stored as a new reading.
 */
@DisplayName("Closed reading dedup (#125)")
class ClosedReadingDedupTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "dedup125");
  private static final Instant T0 = Instant.parse("2024-01-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2024-06-01T00:00:00Z");
  private static final Instant T2 = Instant.parse("2024-12-01T00:00:00Z");

  private MemoryStore store;
  private final List<AdmissionDecision> observed = new ArrayList<>();

  @BeforeEach
  void setUp() {
    store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            null,
            com.integrallis.memory.api.query.RetrievalSettings.defaults().semanticOnly());
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  private MemoryRecord record(String id, String content, Map<String, String> metadata, Instant at) {
    return MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, content, metadata, at);
  }

  private AdmissionDecision admit(MemoryRecord candidate, float... embedding) {
    return store.admit(
        candidate,
        embedding,
        AdmissionSettings.defaults().withoutSemanticDedup(),
        observed::add,
        Instant.now(),
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  @Test
  @DisplayName(
      "a reassertion after a retraction is admitted, not a duplicate: the closed reading does not hold it")
  void reassertionAfterRetractionIsAdmitted() {
    var metadata = Map.of("subject", "london", "predicate", "capital-of");
    admit(record("m1", "London is the capital of England", metadata, T0), 1, 0, 0);

    // Retract m1 at T1
    store.invalidate(
        SCOPE, "m1", InvalidationClaim.of(T1, InvalidationReason.RETRACTED, "test", T1));

    // Reassert same content at T2 (after retraction)
    var reasserted =
        admit(record("m2", "London is the capital of England", metadata, T2), 1, 0, 0.01f);

    // BEFORE #125: this would be ExactDuplicate — WRONG
    // AFTER #125: this must be Admitted — the closed reading at T0 does not hold a T2 candidate
    assertThat(reasserted)
        .as("reassertion after retraction must be admitted, not a duplicate of the closed reading")
        .isInstanceOf(AdmissionDecision.Admitted.class);
  }

  @Test
  @DisplayName(
      "a re-send inside the closed window is still a duplicate: the closed reading holds it")
  void reSendInsideClosedWindowIsDuplicate() {
    var metadata = Map.of("subject", "london", "predicate", "capital-of");
    admit(record("m1", "London is the capital of England", metadata, T0), 1, 0, 0);

    // Retract at T1
    store.invalidate(
        SCOPE, "m1", InvalidationClaim.of(T1, InvalidationReason.RETRACTED, "test", T1));

    // Re-send at T0.5 (inside the valid window [T0, T1))
    var T05 = Instant.parse("2024-03-01T00:00:00Z");
    var resent =
        admit(record("m2", "London is the capital of England", metadata, T05), 1, 0, 0.01f);

    // This IS a duplicate — the closed reading's window covers the candidate's valid-from
    assertThat(resent)
        .as("re-send inside the closed window must still be a duplicate")
        .isInstanceOf(AdmissionDecision.ExactDuplicate.class);
  }

  @Test
  @DisplayName("an open reading with the same content is still a duplicate: it currently holds it")
  void openReadingSameContentIsDuplicate() {
    var metadata = Map.of("subject", "london", "predicate", "capital-of");
    admit(record("m1", "London is the capital of England", metadata, T0), 1, 0, 0);

    // Same content, no retraction — the open reading holds it
    var duplicate =
        admit(record("m2", "London is the capital of England", metadata, T1), 1, 0, 0.01f);

    assertThat(duplicate)
        .as("an open reading with the same content must still be a duplicate")
        .isInstanceOf(AdmissionDecision.ExactDuplicate.class);
  }

  @Test
  @DisplayName("a superseded reading is not an exact duplicate of a later reassertion")
  void supersededReadingIsNotExactDuplicateOfReassertion() {
    var metadata = Map.of("subject", "london", "predicate", "capital-of");
    admit(record("m1", "London is the capital of England", metadata, T0), 1, 0, 0);

    // Supersede m1 with a contradiction at T1 (same subject/predicate)
    var contradictoryMeta =
        Map.of("subject", "london", "predicate", "capital-of", "reference", "New Gazette");
    admit(record("m2", "Paris is the capital of France", contradictoryMeta, T1), 0.9f, 0.1f, 0);

    // m1 is now closed (superseded), m2 is the current incumbent
    // Reassert original content at T2 — should be admitted, not exact-dup of m1
    var reasserted =
        admit(record("m3", "London is the capital of England", metadata, T2), 1, 0, 0.01f);

    // BEFORE #125: would be ExactDuplicate (matching the closed m1) — WRONG
    // AFTER #125: the closed m1 does not hold the T2 candidate, so exact dedup passes.
    // But: m3 contradicts m2 (same subject/predicate), so Contradicts is EXPECTED.
    // The point is: it is NOT ExactDuplicate.
    assertThat(reasserted)
        .as("reassertion must not be an exact duplicate of the superseded reading")
        .isNotInstanceOf(AdmissionDecision.ExactDuplicate.class);
  }
}
