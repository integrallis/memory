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

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.Validation;
import com.integrallis.memory.api.provenance.Validator;
import com.integrallis.memory.api.provenance.Verification;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.MemoryStore;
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
 * #25: with a validator installed, recall checks each memory against its source of truth before it
 * is handed out. Refuted is not injected and is journalled; unresolvable is injected with its
 * status visible; every outcome is a verification event under the validator's identity.
 */
class ValidationOnRecallTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");

  private MemoryStore engine;
  private SecuredMemoryStore store;
  private final List<AdmissionJournal.Entry> lines = new ArrayList<>();

  /** A fake source of truth: the record's content says which outcome it gets. */
  private static final Validator BY_CONTENT =
      new Validator() {
        @Override
        public String id() {
          return "fake-sor";
        }

        @Override
        public Validation validate(MemoryRecord record, Instant now) {
          if (record.content().contains("true")) {
            return new Validation(Validation.Outcome.CONFIRMED, "matches the record of truth");
          }
          if (record.content().contains("false")) {
            return new Validation(Validation.Outcome.REFUTED, "the record of truth says otherwise");
          }
          return new Validation(Validation.Outcome.UNRESOLVABLE, "not in the record of truth");
        }
      };

  @BeforeEach
  void setUp() {
    engine =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            null,
            RetrievalSettings.defaults().semanticOnly());
    engine.admissionJournal(AdmissionJournal.inMemory(lines));
    store = SecuredMemoryStore.withDefaults(engine);
    for (var c : List.of("This is true.", "This is false.", "This is unknown.")) {
      engine.remember(
          MemoryRecord.create(
              c.substring(8, 12), JORDAN, MemoryType.SEMANTIC, c, Map.of("authority", "AGENT"), T0),
          new float[] {1, 0, 0});
    }
  }

  @AfterEach
  void tearDown() {
    engine.close();
  }

  private List<MemoryRecord> recall() {
    return store.recall(SELF, JORDAN, new float[] {1, 0, 0}, 10, MemoryFilter.any(), T1);
  }

  @Test
  void withoutAValidatorRecallIsUnchanged() {
    assertThat(recall()).hasSize(3);
    assertThat(store.validator()).isEmpty();
  }

  @Test
  void aRefutedMemoryIsNotInjectedAndIsJournalled() {
    store.validator(BY_CONTENT);
    lines.clear();

    var ids = recall().stream().map(MemoryRecord::id).toList();

    assertThat(ids).containsExactlyInAnyOrder("true", "unkn");
    assertThat(lines)
        .anySatisfy(
            line -> {
              assertThat(line.recordId()).isEqualTo("fals");
              assertThat(line.outcome()).isEqualTo(AdmissionJournal.Outcome.VERIFIED);
              assertThat(line.detail()).contains("REFUTED").contains("fake-sor");
            });
  }

  @Test
  void anUnresolvableMemoryIsInjectedWithItsStatusVisible() {
    store.validator(BY_CONTENT);

    var unknown = recall().stream().filter(r -> r.id().equals("unkn")).findFirst().orElseThrow();

    assertThat(unknown.metadata()).containsEntry(Validation.STATUS_KEY, "UNRESOLVABLE");
  }

  @Test
  void everyOutcomeIsAVerificationEventUnderTheValidatorsIdentity() {
    store.validator(BY_CONTENT);
    recall();

    for (var id : List.of("true", "fals", "unkn")) {
      var latest =
          Verification.latest(engine.get(JORDAN, id).orElseThrow().metadata()).orElseThrow();
      assertThat(latest.by()).isEqualTo("fake-sor");
      assertThat(latest.note()).isPresent();
    }
  }
}
