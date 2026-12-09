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
package com.integrallis.memory.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.Validation;
import com.integrallis.memory.api.provenance.Validator;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #520 with a validator installed (#25): the current record is appended for a historical record the
 * recall serves. When the validator refutes the historical record, it is withheld, and the current
 * record appended for it is withheld with it, since it stands for nothing served.
 */
class CurrentVersionOnRecallTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-02-01T00:00:00Z");
  private static final Instant AS_OF = Instant.parse("2026-01-15T00:00:00Z");
  private static final Instant NOW = Instant.parse("2026-03-01T00:00:00Z");

  private MemoryStore engine;
  private SecuredMemoryStore store;

  /** A source of truth that refutes the text it is given and confirms everything else. */
  private static Validator refuting(String text) {
    return new Validator() {
      @Override
      public String id() {
        return "refutes-" + text;
      }

      @Override
      public Validation validate(MemoryRecord record, Instant now) {
        return record.content().contains(text)
            ? new Validation(Validation.Outcome.REFUTED, "the record of truth says otherwise")
            : new Validation(Validation.Outcome.CONFIRMED, "matches the record of truth");
      }
    };
  }

  @BeforeEach
  void setUp() {
    engine =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            null,
            RetrievalSettings.defaults().semanticOnly());
    engine.appendCurrentVersion(true);
    store = SecuredMemoryStore.withDefaults(engine);
    engine.remember(
        MemoryRecord.create(
            "old", JORDAN, MemoryType.SEMANTIC, "Jordan works at Acme.", Map.of(), T0),
        new float[] {1, 0, 0});
    engine.supersede(
        JORDAN,
        "old",
        null,
        MemoryRecord.create(
            "new", JORDAN, MemoryType.SEMANTIC, "Jordan works at Globex.", Map.of(), T1),
        new float[] {0, 1, 0},
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T1,
        "jordan",
        MemoryStore.CandidateAccess.system("test"));
  }

  @AfterEach
  void tearDown() {
    engine.close();
  }

  private List<String> recallAsOf() {
    return store
        .recall(
            SELF,
            JORDAN,
            "Where does Jordan work?",
            new float[] {1, 0, 0},
            10,
            MemoryFilter.any().validAt(AS_OF),
            NOW)
        .stream()
        .map(MemoryRecord::id)
        .toList();
  }

  @Test
  void theCurrentRecordFollowsAHistoricalRecordTheValidatorConfirms() {
    store.validator(refuting("nothing of the kind"));

    assertThat(recallAsOf()).containsExactly("old", "new");
  }

  @Test
  void aCurrentRecordWhoseHistoricalRecordWasRefutedIsNotServed() {
    store.validator(refuting("Acme"));

    assertThat(recallAsOf()).isEmpty();
  }

  @Test
  void aCurrentRecordTheValidatorRefutesIsNotServedAndTheHistoricalOneIsUnmarked() {
    store.validator(refuting("Globex"));

    var served =
        store.recall(
            SELF,
            JORDAN,
            "Where does Jordan work?",
            new float[] {1, 0, 0},
            10,
            MemoryFilter.any().validAt(AS_OF),
            NOW);
    assertThat(served).extracting(MemoryRecord::id).containsExactly("old");
    assertThat(served.getFirst().metadata()).doesNotContainKey(MemoryStore.CURRENT_VERSION_KEY);
  }
}
