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
package com.integrallis.memory.core.dreaming;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * #29: the precondition acceptance compares. The state hash moves with every locked write and with
 * nothing that is written without the lock (recall's access-time write-back, read-side journal
 * lines), and {@link MemoryStore#atomically} holds the lock for its whole action.
 */
class GenerationStateHashTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  @Test
  void aRecallAndAReadSideJournalLineMoveTheContentHashButNotTheStateHash() {
    var store = storeWithJournal();
    store.remember(record("m1", "Jordan prefers email."), new float[] {1, 0, 0});
    var before = Generation.of(store, SCOPE);

    assertThat(store.recall(SCOPE, new float[] {1, 0, 0}, 5, MemoryFilter.any(), T0.plusSeconds(9)))
        .hasSize(1);
    store.journalRead(
        SCOPE,
        AdmissionJournal.Outcome.GRANT_USED,
        "agent a read b: 1 of cap 1",
        WriteAuthority.AGENT,
        T0);

    var after = Generation.of(store, SCOPE);
    assertThat(after.contentHash()).isNotEqualTo(before.contentHash());
    assertThat(after.journal().orElseThrow()).hasSize(2);
    assertThat(after.writtenEntries()).hasSize(1);
    assertThat(after.stateHash()).isEqualTo(before.stateHash());
    assertThat(after.basis().state()).contains(before.stateHash());
  }

  @Test
  void everyLockedWriteMovesTheStateHash() {
    var store = storeWithJournal();
    store.remember(record("m1", "Jordan prefers email."), new float[] {1, 0, 0});
    var states = new ArrayList<String>();
    states.add(Generation.of(store, SCOPE).stateHash());

    store.remember(record("m2", "Jordan works at Initech."), new float[] {0, 1, 0});
    states.add(Generation.of(store, SCOPE).stateHash());
    store.invalidate(
        SCOPE, "m2", InvalidationClaim.of(T0, InvalidationReason.RETRACTED, "jordan", T0));
    states.add(Generation.of(store, SCOPE).stateHash());
    store.journalProposalAccepted(SCOPE, "p1", "accepted", T0, java.util.List.of());
    states.add(Generation.of(store, SCOPE).stateHash());

    assertThat(states).doesNotHaveDuplicates();
  }

  @Test
  void withoutAJournalTheStateHashStillCoversEveryRecord() {
    var store = store();
    store.remember(record("m1", "Jordan prefers email."), new float[] {1, 0, 0});
    var before = Generation.of(store, SCOPE).stateHash();
    store.remember(record("m2", "Jordan works at Initech."), new float[] {0, 1, 0});
    assertThat(Generation.of(store, SCOPE).stateHash()).isNotEqualTo(before);
  }

  @Test
  void atomicallyHandsTheActionTheSnapshotAndLetsItWriteThroughTheStore() {
    var store = storeWithJournal();
    store.remember(record("m1", "Jordan prefers email."), new float[] {1, 0, 0});
    var expected = Generation.of(store, SCOPE).stateHash();

    var written =
        store.atomically(
            SCOPE,
            snapshot -> {
              var seen = new Generation(SCOPE, snapshot.records(), snapshot.journal());
              assertThat(seen.stateHash()).isEqualTo(expected);
              // Reentrant: the store's own mutators take the lock again on this thread.
              store.remember(record("m2", "Written under the hold."), new float[] {0, 1, 0});
              return seen.records().size();
            });

    assertThat(written).isEqualTo(1);
    assertThat(store.get(SCOPE, "m2")).isPresent();
  }

  private static MemoryStore store() {
    return new MemoryStore(
        new InMemoryDocumentStore(),
        new BruteForceVectorIndex(3),
        null,
        RetrievalSettings.defaults().semanticOnly());
  }

  private static MemoryStore storeWithJournal() {
    var store = store();
    List<AdmissionJournal.Entry> lines = Collections.synchronizedList(new ArrayList<>());
    store.admissionJournal(AdmissionJournal.inMemory(lines));
    return store;
  }

  private static MemoryRecord record(String id, String content) {
    return MemoryRecord.create(
        id, SCOPE, MemoryType.SEMANTIC, content, Map.of(WriteAuthority.KEY, "AGENT"), T0);
  }
}
