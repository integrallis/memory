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
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.temporal.StaleAfter;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * #612 item 2a: {@code exclude-stale} (#58, #587) holds on the claim walk too. With {@code
 * graphHops > 0} a recall walks the claim graph from what it retrieved; a claim whose authored
 * {@code stale_after} has come by the recall's valid-time instant is not an edge in that walk, as
 * it is not a result of the recall itself. The walk believes at the recall's valid-time instant, so
 * a recall as of before the date still walks through the claim.
 */
class StaleClaimWalkTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant STALE_FROM = Instant.parse("2026-03-15T00:00:00Z");
  private static final Instant NOW = Instant.parse("2026-04-01T00:00:00Z");

  /** Igor's spouse (similar to the query), then where she died (reachable only by walking). */
  private List<String> walk(boolean excludeStale, MemoryFilter filter) {
    var settings =
        RetrievalSettings.defaults().semanticOnly().withGraphHops(2).withNarratedExpansion(false);
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            new Bm25TextIndex(),
            settings)) {
      store.excludeStale(excludeStale);
      admit(store, "hop1", "igor-of-kiev", "spouse", "Olga of Kiev", "Igor married Olga.", null, 0);
      admit(
          store,
          "hop2",
          "olga-of-kiev",
          "death-place",
          "Rodez",
          "She died in Rodez.",
          "2026-03-15",
          1);
      return store
          .recall(
              SCOPE, "who was the spouse of Igor of Kiev", new float[] {1, 0, 0}, 1, filter, NOW)
          .stream()
          .map(MemoryRecord::id)
          .toList();
    }
  }

  private static void admit(
      MemoryStore store,
      String id,
      String subject,
      String predicate,
      String object,
      String text,
      String staleAfter,
      int axis) {
    var metadata = new HashMap<String, String>();
    metadata.put("subject", subject);
    metadata.put("predicate", predicate);
    metadata.put("object", object);
    if (staleAfter != null) {
      metadata.put(StaleAfter.KEY, staleAfter);
    }
    var vector = new float[3];
    vector[axis] = 1;
    var at = T0.plus(Duration.ofHours(axis));
    store.admit(
        MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, text, metadata, at),
        vector,
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        at,
        MemoryStore.CandidateAccess.system("test: writes the engine directly"));
  }

  @Test
  void aStaleClaimIsNoEdgeInTheWalkWhileExcludeStaleIsOn() {
    assertThat(walk(false, MemoryFilter.any())).containsExactly("hop1", "hop2");
    assertThat(walk(true, MemoryFilter.any())).containsExactly("hop1");
  }

  @Test
  void aRecallAsOfBeforeTheDateWalksThroughTheClaim() {
    var before = MemoryFilter.any().validAt(STALE_FROM.minusSeconds(1));
    assertThat(walk(true, before)).containsExactly("hop1", "hop2");
    assertThat(walk(true, MemoryFilter.any().validAt(STALE_FROM))).containsExactly("hop1");
  }
}
