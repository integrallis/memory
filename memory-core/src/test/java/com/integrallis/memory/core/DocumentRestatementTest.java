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
import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.model.SourceLayer;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #687 at the store: a cited fact restated from another document is the held fact's duplicate, and
 * the held fact's citation becomes both documents'. A fact stated directly, citing no document, is
 * never made to depend on one that restates it.
 */
class DocumentRestatementTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
  private static final String FACT = "Jordan's employer is Acme";

  private MemoryStore store;

  @BeforeEach
  void setUp() {
    store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(4),
            null,
            RetrievalSettings.defaults().semanticOnly());
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  private AdmissionDecision admit(String id, String source) {
    var metadata = new HashMap<String, String>();
    metadata.put("subject", "jordan");
    metadata.put("predicate", "employer");
    metadata.put("object", "Acme");
    if (source != null) {
      metadata.putAll(SourceLayer.cite(Map.of(), source, "a document", FACT));
    }
    var record = MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC.id(), FACT, metadata, T0);
    return store.admit(
        record,
        new float[] {1, 0, 0, 0},
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T0,
        MemoryStore.CandidateAccess.system("test"));
  }

  @Test
  void aRestatingDocumentIsADuplicateWhoseCitationJoinsTheHeldFact() {
    admit("f1", "s1");
    var second = admit("f2", "s2");

    assertThat(second).isInstanceOf(AdmissionDecision.ExactDuplicate.class);
    assertThat(((AdmissionDecision.ExactDuplicate) second).existingId()).isEqualTo("f1");
    assertThat(store.get(SCOPE, "f2")).isEmpty();
    var held = store.get(SCOPE, "f1").orElseThrow();
    assertThat(held.metadata()).containsEntry(SourceLayer.SOURCE_ID_KEY, "s1,s2");
    assertThat(Derivation.sourceIdsOf(held)).containsExactly("s1", "s2");
  }

  @Test
  void aFactStatedDirectlyIsNotMadeToDependOnADocumentThatRestatesIt() {
    admit("f1", null);
    admit("f2", "s2");

    var held = store.get(SCOPE, "f1").orElseThrow();
    assertThat(held.metadata())
        .doesNotContainKey(SourceLayer.SOURCE_ID_KEY)
        .doesNotContainKey(Derivation.DERIVED_FROM_KEY);
  }
}
