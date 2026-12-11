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

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.model.WorkingMemory;
import com.integrallis.memory.api.query.RetrievalSettings;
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
 * Review of PR #456, D6: a session promotion past the admission quota discards the refused staged
 * memories. promoteLocked() counts a quota Refused as "refused" and then clears the whole staging
 * area (WorkingMemorySessions.java:2140-2143); the server answers 200 (SessionController.java:163).
 * A quota refusal is documented as retryable ("the same write may be admitted ... after a restart",
 * MemoryApiController.refusalStatus), so dropping it loses data.
 */
class Review456PromotionTest {

  private static final MemoryScope SESSION = MemoryScope.of("acme", "jordan").withSession("s1");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[3];
          v[Math.floorMod(text.charAt(0), 3)] = 1;
          return v;
        }

        @Override
        public int dimension() {
          return 3;
        }
      };

  private final MemoryStore longTerm =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(3),
          null,
          RetrievalSettings.defaults().semanticOnly());

  @AfterEach
  void tearDown() {
    longTerm.close();
  }

  @Test
  void aQuotaRefusedStagedMemoryIsNotDiscardedByPromotion() {
    longTerm.admissionQuota(new InMemoryAdmissionQuota(1));
    var sessions = new WorkingMemorySessions(new InMemoryDocumentStore(), longTerm);
    sessions.save(
        new WorkingMemory(
            SESSION,
            List.of(),
            Optional.empty(),
            List.of(
                MemoryRecord.create(
                    "x-a", SESSION, MemoryType.SEMANTIC, "Jordan moves to Lisbon.", Map.of(), T0),
                MemoryRecord.create(
                    "x-b", SESSION, MemoryType.SEMANTIC, "Builds use Gradle.", Map.of(), T0)),
            Map.of(),
            WorkingMemory.DEFAULT_MAX_TOKENS,
            Duration.ofHours(1),
            T0,
            T0));

    var result =
        sessions.promote(
            SESSION,
            EMBEDDER,
            AdmissionSettings.defaults(),
            MemoryGovernor.none(),
            T0,
            true,
            com.integrallis.memory.api.provenance.WriteAuthority.AGENT,
            com.integrallis.memory.api.provenance.Trust.REPORTED,
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                "test: writes the engine directly"),
            java.util.Map.of());

    assertThat(result.admitted()).isEqualTo(1);
    assertThat(result.refused()).isEqualTo(1);
    // The refused one must survive somewhere: still staged, or written. Today it is in neither.
    var stillStaged = sessions.get(SESSION, T0).map(WorkingMemory::staged).orElse(List.of()).size();
    assertThat(stillStaged)
        .as("quota-refused staged memory kept for a later promotion")
        .isEqualTo(1);
  }
}
