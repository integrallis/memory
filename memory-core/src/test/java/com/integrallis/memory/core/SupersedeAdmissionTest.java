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
import com.integrallis.memory.api.admission.WritePolicies;
import com.integrallis.memory.api.admission.WritePolicy;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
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
import org.junit.jupiter.api.Test;

/**
 * An explicit supersede is one decision, not a retirement followed by a hope (#15). It used to
 * close the old version and then admit the replacement, so a replacement that admission did not
 * store — a policy refusal, or a duplicate — left the memory retired with nothing in its place, or
 * pointing at an id that was never written.
 */
class SupersedeAdmissionTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");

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

  private static MemoryRecord record(String id, String content, String authority) {
    return MemoryRecord.create(
        id, SCOPE, MemoryType.SEMANTIC, content, Map.of("authority", authority), T0);
  }

  private MemoryRecord seed(String id, String content) {
    var r = record(id, content, "HUMAN");
    store.admit(
        r,
        new float[] {1, 0, 0},
        AdmissionSettings.defaults(),
        d -> {},
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    return store.get(SCOPE, id).orElseThrow();
  }

  private AdmissionDecision supersede(MemoryRecord old, MemoryRecord replacement) {
    return store.supersede(
        SCOPE,
        old.id(),
        old.contentHash(),
        replacement,
        new float[] {0, 1, 0},
        AdmissionSettings.defaults(),
        d -> {},
        T1,
        "riley",
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  private List<Outcome> outcomes() {
    return lines.stream().map(AdmissionJournal.Entry::outcome).toList();
  }

  @Test
  void anAuthorityThePolicyDoesNotAdmitLeavesTheOldVersionCurrent() {
    var old = seed("m1", "Jordan prefers email.");
    store.writePolicies(WritePolicies.of(WritePolicy.of("HUMAN", "HUMAN"), Map.of()));

    var decision = supersede(old, record("m2", "Jordan prefers phone.", "FILE_EDIT"));

    assertThat(decision).isInstanceOf(AdmissionDecision.Refused.class);
    assertThat(store.get(SCOPE, "m1").orElseThrow().validity().isOpenValidity()).isTrue();
    assertThat(store.get(SCOPE, "m2")).isEmpty();
    assertThat(outcomes()).containsExactly(Outcome.ADMITTED, Outcome.REFUSED);
  }

  @Test
  void anAuthorityThatMayAdmitButNotSupersedeIsRefusedAndWritesNothing() {
    var old = seed("m1", "Jordan prefers email.");
    store.writePolicies(WritePolicies.of(WritePolicy.of("HUMAN,FILE_EDIT", "HUMAN"), Map.of()));

    var decision = supersede(old, record("m2", "Jordan prefers phone.", "FILE_EDIT"));

    assertThat(decision).isInstanceOf(AdmissionDecision.Refused.class);
    assertThat(((AdmissionDecision.Refused) decision).reason()).contains("may not supersede");
    assertThat(store.get(SCOPE, "m1").orElseThrow().validity().isOpenValidity()).isTrue();
    assertThat(store.get(SCOPE, "m2")).isEmpty();
  }

  @Test
  void aContentIdenticalReplacementIsANoOp() {
    var old = seed("m1", "Jordan prefers email.");
    var same =
        new MemoryRecord(
            "m2",
            SCOPE,
            old.typeId(),
            old.content(),
            old.metadata(),
            old.validity(),
            T1,
            0L,
            old.importance(),
            old.access());

    var decision = supersede(old, same);

    assertThat(decision).isInstanceOf(AdmissionDecision.ExactDuplicate.class);
    assertThat(((AdmissionDecision.ExactDuplicate) decision).existingId()).isEqualTo("m1");
    assertThat(store.get(SCOPE, "m1").orElseThrow().validity().isOpenValidity()).isTrue();
    assertThat(store.get(SCOPE, "m1").orElseThrow().contentHash()).isEqualTo(old.contentHash());
    assertThat(outcomes()).doesNotContain(Outcome.RETIRED);
  }

  @Test
  void aReplacementIdenticalToAnotherOpenMemoryPointsTheOldVersionAtIt() {
    var old = seed("m1", "Jordan prefers email.");
    seed("other", "Jordan prefers phone.");

    var decision = supersede(old, record("m2", "Jordan prefers phone.", "HUMAN"));

    assertThat(decision).isInstanceOf(AdmissionDecision.ExactDuplicate.class);
    var closed = store.get(SCOPE, "m1").orElseThrow();
    assertThat(closed.validity().isOpenValidity()).isFalse();
    assertThat(closed.metadata()).containsEntry(MemoryStore.SUPERSEDED_BY_KEY, "other");
    assertThat(store.get(SCOPE, "m2")).isEmpty();
  }

  @Test
  void aReplacementIdenticalOnlyToAClosedReadingIsStoredNotDropped() {
    var retracted = seed("old-fact", "Jordan prefers phone.");
    store.invalidate(
        SCOPE, retracted.id(), InvalidationClaim.of(T0, InvalidationReason.RETRACTED, "riley", T0));
    var old = seed("m1", "Jordan prefers email.");

    var decision = supersede(old, record("m2", "Jordan prefers phone.", "HUMAN"));

    assertThat(decision).isInstanceOf(AdmissionDecision.Admitted.class);
    assertThat(store.get(SCOPE, "m2").orElseThrow().validity().isOpenValidity()).isTrue();
    assertThat(store.get(SCOPE, "m1").orElseThrow().metadata())
        .containsEntry(MemoryStore.SUPERSEDED_BY_KEY, "m2");
  }
}
