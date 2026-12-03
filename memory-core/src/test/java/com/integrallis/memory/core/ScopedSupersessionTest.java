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
import java.util.LinkedHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #39: Scoped supersession — only conflict-bearing types participate in claim supersession.
 * Semantic and entity types supersede by default; episodic and summary types store beside the
 * incumbent without retiring it.
 */
class ScopedSupersessionTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

  private MemoryStore store;

  @AfterEach
  void tearDown() {
    if (store != null) {
      store.close();
    }
  }

  private MemoryStore storeWithConflictBearing(java.util.function.Predicate<String> predicate) {
    var s =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(16),
            new Bm25TextIndex(),
            RetrievalSettings.defaults());
    s.typeConflictBearing(predicate);
    return s;
  }

  private AdmissionDecision admit(String id, MemoryType type, String content, Instant at) {
    var metadata = new LinkedHashMap<String, String>();
    metadata.put("subject", "project-alpha");
    metadata.put("predicate", "owner");
    var vector = new float[16];
    vector[0] = 1.0f;
    return store.admit(
        MemoryRecord.create(id, SCOPE, type, content, metadata, at),
        vector,
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        at,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  private float[] queryVector() {
    var v = new float[16];
    v[0] = 1.0f;
    return v;
  }

  @Test
  void aConflictBearingTypeSupersedesItsIncumbent() {
    // Semantic is conflict-bearing by default → the second claim supersedes the first.
    store = storeWithConflictBearing(t -> MemoryType.SEMANTIC.id().equals(t));

    var first = admit("m1", MemoryType.SEMANTIC, "Alice owns project alpha.", T0);
    assertThat(first).isInstanceOf(AdmissionDecision.Admitted.class);

    var second = admit("m2", MemoryType.SEMANTIC, "Bob owns project alpha.", T0);
    assertThat(second).isInstanceOf(AdmissionDecision.Contradicts.class);
  }

  @Test
  void aNonConflictBearingTypeIsStoredBesideTheIncumbent() {
    // Episodic is NOT conflict-bearing → the second memory stores beside the first.
    store = storeWithConflictBearing(t -> false);

    var first = admit("m1", MemoryType.EPISODIC, "Alice owns project alpha.", T0);
    assertThat(first).isInstanceOf(AdmissionDecision.Admitted.class);

    var second = admit("m2", MemoryType.EPISODIC, "Bob owns project alpha.", T0);
    assertThat(second).isInstanceOf(AdmissionDecision.Admitted.class);

    // Both are still current.
    var recalled =
        store.recall(
            SCOPE,
            "owner",
            queryVector(),
            10,
            com.integrallis.memory.api.query.MemoryFilter.any(),
            T0);
    assertThat(recalled).hasSize(2);
  }

  @Test
  void whenNoPredicateIsSet_everythingIsConflictBearingForBackwardCompatibility() {
    // Default: no typeConflictBearing predicate set → contradiction detection runs for all types.
    store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(16),
            new Bm25TextIndex(),
            RetrievalSettings.defaults());

    var first = admit("m1", MemoryType.EPISODIC, "Alice owns project alpha.", T0);
    assertThat(first).isInstanceOf(AdmissionDecision.Admitted.class);

    var second = admit("m2", MemoryType.EPISODIC, "Bob owns project alpha.", T0);
    // Without the scoped gate, episodic also gets superseded — this is today's behavior.
    assertThat(second).isInstanceOf(AdmissionDecision.Contradicts.class);
  }

  @Test
  void mixedTypes_conflictBearingSupersedes_nonConflictBearingIsStoredBeside() {
    // Semantic supersedes; episodic stores beside.
    store =
        storeWithConflictBearing(
            t -> MemoryType.SEMANTIC.id().equals(t) || MemoryType.ENTITY.id().equals(t));

    var semantic1 = admit("s1", MemoryType.SEMANTIC, "Alice owns project alpha.", T0);
    assertThat(semantic1).isInstanceOf(AdmissionDecision.Admitted.class);

    var episodic1 = admit("e1", MemoryType.EPISODIC, "Meeting about project alpha.", T0);
    assertThat(episodic1).isInstanceOf(AdmissionDecision.Admitted.class);

    // Semantic claim supersedes.
    var semantic2 = admit("s2", MemoryType.SEMANTIC, "Bob owns project alpha.", T0);
    assertThat(semantic2).isInstanceOf(AdmissionDecision.Contradicts.class);

    // Episodic does NOT supersede.
    var episodic2 = admit("e2", MemoryType.EPISODIC, "Status update on project alpha.", T0);
    assertThat(episodic2).isInstanceOf(AdmissionDecision.Admitted.class);

    var recalled =
        store.recall(
            SCOPE,
            "project alpha",
            queryVector(),
            10,
            com.integrallis.memory.api.query.MemoryFilter.any(),
            T0);
    // semantic2 (superseded semantic1, so only s2 is current), plus e1 and e2 (both current).
    assertThat(recalled).hasSize(3);
  }
}
