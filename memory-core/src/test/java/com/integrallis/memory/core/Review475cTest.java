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
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Review of #475 at adadf61a. */
class Review475cTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

  // ---------------------------------------------------------------------------------------------
  // G1. The structure guard (CandidateAccessTest#theAdmissionPathReadsStoredRecordsOnlyThrough
  //     TheCandidateLookup) forbids only these literal substrings. Each line below is a direct,
  //     view-less read of the segment that compiles inside a covered method (verified by inserting
  //     all four into adjudicationIncumbent at adadf61a: the guard PASSED). This test applies the
  //     guard's own list to them and expects each to be caught.
  // ---------------------------------------------------------------------------------------------
  @Test
  void theStructureGuardCatchesEveryDirectReadForm() {
    // The guard's own list, read from it rather than copied (#469): the review copied the list as
    // it stood at adadf61a, which is what this test showed could be escaped.
    var forbidden = CandidateAccessTest.FORBIDDEN;
    var escapes =
        List.of(
            "var a = idsByClaimKey.get(key);",
            "var b = this.get(candidate.scope(), id);",
            "var c = rawDocuments.contains(key);",
            "var d = withClaimKeyOf(candidate);");
    for (var line : escapes) {
      assertThat(forbidden.stream().anyMatch(line::contains))
          .as("guard catches: %s", line)
          .isTrue();
    }
  }

  // ---------------------------------------------------------------------------------------------
  // V1. visibleNeighbours stops at k >= MAX_NEIGHBOUR_FETCH (k = 5, 20, 80, 320, 1280, 5120) and
  //     returns what it has, silently. Its javadoc says it over-fetches "until it has n visible
  //     ones or the segment runs out". With more hidden neighbours than the cap ahead of a visible
  //     near duplicate, the duplicate is missed and nothing is counted.
  // ---------------------------------------------------------------------------------------------
  @Test
  void aVisibleNearDuplicateBehindTheFetchCapIsStillFound() {
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(4),
            new Bm25TextIndex(),
            RetrievalSettings.defaults())) {
      var same = new float[] {1, 0, 0, 0};
      for (var i = 0; i < 5200; i++) {
        store.remember(
            MemoryRecord.create(
                "h" + i, JORDAN, MemoryType.SEMANTIC, "hidden " + i, Map.of("hidden", "true"), T0),
            same);
      }
      store.remember(
          MemoryRecord.create("v1", JORDAN, MemoryType.SEMANTIC, "visible note", Map.of(), T0),
          same);
      var visibleOnly =
          MemoryStore.CandidateAccess.of(
              "review475c-visible-only", r -> !"true".equals(r.metadata().get("hidden")));

      var decision =
          store.admit(
              MemoryRecord.create("c1", JORDAN, MemoryType.SEMANTIC, "a new note", Map.of(), T0),
              same,
              AdmissionSettings.defaults(),
              MemoryGovernor.none(),
              T0,
              visibleOnly);

      assertThat(decision).isInstanceOf(AdmissionDecision.NearDuplicate.class);
    }
  }
}
