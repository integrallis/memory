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

import com.integrallis.memory.api.admission.AdmissionJournal;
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
import java.util.ArrayList;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Erasure has to defeat every structure, not just the ones that hold records.
 *
 * <p>{@code MemoryStoreTest} already pins that erasure removes documents and beats an {@code as-of}
 * query, which is the retraction/erasure distinction. What it never covered is the <em>derived</em>
 * state, because every fixture there stores records with no {@code subject} or {@code predicate},
 * so the claim index those tests exercise is empty.
 *
 * <p>That gap matters because of how the claim index is keyed: {@code segment ∥ subject ∥
 * predicate}. <b>The subject is inside the key.</b> So an erasure that deletes documents and
 * indexes and stops there leaves the erased person's name resident in a live map, and leaves their
 * relation readable through {@link MemoryStore#knownPredicates}, which is public and walks exactly
 * those keys.
 *
 * <p>The correctness cost is small and self-limiting — a stale id resolves to a deleted document
 * and is skipped. The compliance cost is not: "we deleted the records" is not the commitment an
 * erasure request creates.
 */
class ExcisionResidueTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-03-02T00:00:00Z");

  private static MemoryStore store(AdmissionJournal journal) {
    var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            new Bm25TextIndex(),
            RetrievalSettings.defaults());
    store.admissionJournal(journal);
    return store;
  }

  /** A claim, so that the claim index — the structure that carries the subject — is populated. */
  private static MemoryRecord claim(String id, String value) {
    return MemoryRecord.create(
        id,
        SCOPE,
        MemoryType.SEMANTIC,
        value,
        Map.of("subject", "jordan-quill", "predicate", "diagnosis"),
        T0);
  }

  @Test
  @DisplayName("erasure clears the claim index, so no relation survives the subject")
  void erasureClearsTheClaimIndex() {
    try (var store = store(AdmissionJournal.none())) {
      store.remember(claim("c1", "asthma"), new float[] {1, 0, 0});
      assertThat(store.knownPredicates(SCOPE, 10, owner -> true, record -> true).predicates())
          .containsExactly("diagnosis");

      store.erase(SCOPE, "req-1", T1, "dpo@acme", true);

      // Before the fix this returned ["diagnosis"], read off a key that still contained
      // "jordan-quill" -- the erased subject, resident and readable.
      assertThat(store.knownPredicates(SCOPE, 10, owner -> true, record -> true).predicates())
          .isEmpty();
    }
  }

  @Test
  @DisplayName("erasure leaves another segment's claim index untouched")
  void erasureIsSegmentScoped() {
    var other = MemoryScope.of("globex", "sam");
    try (var store = store(AdmissionJournal.none())) {
      store.remember(claim("ours", "asthma"), new float[] {1, 0, 0});
      store.remember(
          MemoryRecord.create(
              "theirs",
              other,
              MemoryType.SEMANTIC,
              "eczema",
              Map.of("subject", "sam-ridge", "predicate", "diagnosis"),
              T0),
          new float[] {0, 1, 0});

      store.erase(SCOPE, "req-1", T1, "dpo@acme", true);

      assertThat(store.knownPredicates(SCOPE, 10, owner -> true, record -> true).predicates())
          .isEmpty();
      assertThat(store.knownPredicates(other, 10, owner -> true, record -> true).predicates())
          .containsExactly("diagnosis");
    }
  }

  @Test
  @DisplayName("the fact of erasure is journalled even though its content is not")
  void erasureIsAudited() {
    var entries = new ArrayList<AdmissionJournal.Entry>();
    try (var store = store(AdmissionJournal.inMemory(entries))) {
      store.remember(claim("c1", "asthma"), new float[] {1, 0, 0});
      entries.clear();

      store.erase(SCOPE, "req-1", T1, "dpo@acme", true);

      // An erasure that leaves no trace is indistinguishable from data loss. The entry records
      // that an erasure happened and which request it fulfilled -- and carries no subject, because
      // the subject is the thing being erased.
      assertThat(entries).hasSize(1);
      var entry = entries.getFirst();
      assertThat(entry.outcome()).isEqualTo(AdmissionJournal.Outcome.EXCISED);
      assertThat(entry.subject()).isEmpty();
      assertThat(entry.predicate()).isEmpty();
      assertThat(entry.detail()).contains("req-1");
      assertThat(entry.toJsonLine()).doesNotContain("jordan-quill");
    }
  }

  @Test
  @DisplayName("erasure redacts the subject from journal entries already written about it")
  void erasureRedactsPriorJournalEntries() {
    var entries = new ArrayList<AdmissionJournal.Entry>();
    try (var store = store(AdmissionJournal.inMemory(entries))) {
      // Through admit(), not remember(): only the admission path journals, which is what makes the
      // trail the place a subject is written down a second time.
      store.admit(
          claim("c1", "asthma"),
          new float[] {1, 0, 0},
          AdmissionSettings.defaults(),
          MemoryGovernor.none(),
          T0,
          com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
              "test: writes the engine directly"));

      // The admission trail names the subject; that is the point of it. After erasure it must not.
      assertThat(entries).anyMatch(e -> e.toJsonLine().contains("jordan-quill"));

      var certificate = store.erase(SCOPE, "req-1", T1, "dpo@acme", true);

      // Hidden from every read at once, by the segment's epoch (#317); removed from the journal by
      // the purge pass, which counts what it removed.
      assertThat(store.journalEntries(SCOPE).orElseThrow())
          .noneMatch(e -> e.toJsonLine().contains("jordan-quill"));
      assertThat(certificate.complete()).isTrue();
      assertThat(certificate.journalRedactable()).isTrue();
      // No count at erasure: nothing has been removed or counted yet, and a 0 would be false.
      assertThat(certificate.journalEntriesRedacted()).isEmpty();
      // The count the pass records on the PURGED certificate: the one admission line.
      var counted = store.reRedactJournal(certificate);
      assertThat(counted).hasValue(1);
      var purged =
          MemoryStore.rolledForward(
                  certificate, certificate.purgeDeadline(), certificate.recordsErased(), counted)
              .purged(T1);
      assertThat(purged.journalEntriesRedacted()).hasValue(1);
      assertThat(purged.complete()).isTrue();
      store.purgeErasedBytes();
      assertThat(entries).noneMatch(e -> e.toJsonLine().contains("jordan-quill"));
    }
  }

  @Test
  @DisplayName("a journal that cannot redact yields an incomplete certificate, not a silent pass")
  void unredactableJournalIsReportedIncomplete() {
    // The default `redact` is "cannot" -- an implementation that only knows how to append. The
    // records still go; what must not happen is the caller being told the erasure was complete.
    AdmissionJournal appendOnly = AdmissionJournal.appendOnly(entry -> {});
    try (var store = store(appendOnly)) {
      store.remember(claim("c1", "asthma"), new float[] {1, 0, 0});

      var certificate = store.erase(SCOPE, "req-1", T1, "dpo@acme", true);

      assertThat(certificate.recordsErased()).isEqualTo(1);
      assertThat(certificate.complete()).isFalse();
      assertThat(certificate.journalEntriesRedacted()).isEmpty();
      // The records are gone regardless -- an unredactable trail must not block the erasure.
      assertThat(store.get(SCOPE, "c1")).isEmpty();
    }
  }
}
