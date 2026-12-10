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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.codec.MemoryRecordCodec;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #696: ',' separates the ids every record link names, so no new record is stored under an id that
 * holds one. A record stored under such an id before the rule keeps it: it reads back, it can still
 * be superseded and retired, because those rewrite the stored record, and a task revert reinstates
 * it under an id that extends its own.
 */
class CommaInRecordIdTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

  private InMemoryDocumentStore documents;
  private MemoryStore store;
  private int axis;

  @BeforeEach
  void setUp() {
    documents = new InMemoryDocumentStore();
    store =
        new MemoryStore(
            documents,
            new BruteForceVectorIndex(16),
            null,
            RetrievalSettings.defaults().semanticOnly());
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  private float[] vector() {
    var v = new float[16];
    v[axis++ % 16] = 1;
    return v;
  }

  private static MemoryRecord record(String id, String content) {
    return MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC.id(), content, Map.of(), T0);
  }

  @Test
  void aNewRecordIsNotStoredUnderAnIdHoldingTheLinkSeparator() {
    assertThatThrownBy(() -> store.remember(record("facts/a,b--1", "the plan"), vector()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("','");
    assertThat(store.get(SCOPE, "facts/a,b--1")).isEmpty();
  }

  @Test
  void aRecordStoredUnderSuchAnIdBeforeTheRuleReadsBackAndCanBeSupersededAndRetired() {
    var legacy = record("facts/a,b--legacy", "the old plan");
    var retired = record("facts/c,d--legacy", "another old plan");
    // Written as a store before #696 left them: an unstamped value under each record's key.
    for (var stored : List.of(legacy, retired)) {
      documents.put(
          "memory:" + SCOPE.segmentKey() + '\u001F' + stored.id(),
          MemoryRecordCodec.encode(stored));
    }
    store.reindex(List.of(SCOPE), text -> vector());
    assertThat(store.get(SCOPE, legacy.id())).isPresent();

    assertThat(store.invalidate(SCOPE, retired.id(), T0.plusSeconds(30))).isTrue();
    assertThat(current(store.get(SCOPE, retired.id()).orElseThrow())).isFalse();

    store.supersede(
        SCOPE,
        legacy.id(),
        null,
        record("plan-v2", "the new plan"),
        vector(),
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T0.plusSeconds(60),
        "jordan",
        MemoryStore.CandidateAccess.system("test"));
    var closed = store.get(SCOPE, legacy.id()).orElseThrow();
    assertThat(current(closed)).isFalse();
    assertThat(closed.metadata()).containsEntry(MemoryStore.SUPERSEDED_BY_KEY, "plan-v2");
    assertThat(current(store.get(SCOPE, "plan-v2").orElseThrow())).isTrue();
  }

  @Test
  void aTaskRevertReinstatesALegacyRecordUnderAnIdThatExtendsItsOwn() {
    var early =
        MemoryRecord.create(
            "facts/a,b--early",
            SCOPE,
            MemoryType.SEMANTIC.id(),
            "Jordan's badge number is 4417.",
            Map.of(Trust.TRUST_KEY, "REPORTED"),
            T0);
    documents.put(
        "memory:" + SCOPE.segmentKey() + '\u001F' + early.id(), MemoryRecordCodec.encode(early));
    store.reindex(List.of(SCOPE), text -> vector());
    // The task's write: the same text, more trusted, merged over the legacy record.
    var late =
        MemoryRecord.create(
            "late",
            SCOPE,
            MemoryType.SEMANTIC.id(),
            early.content(),
            Map.of(Trust.TRUST_KEY, "AUTHORITATIVE"),
            T0.plusSeconds(120));
    store.remember(late, vector());
    var claim =
        InvalidationClaim.causedBy(
                T0.plusSeconds(180),
                InvalidationReason.SUPERSEDED,
                late.contentHash(),
                "dreamer",
                T0.plusSeconds(180))
            .withProvenance("proposal-1");
    assertThat(store.retireInFavourOf(SCOPE, early.id(), "late", claim)).isTrue();

    var system = MemoryStore.CandidateAccess.system("test");
    var plan = store.planTaskRevert(SCOPE, T0.plusSeconds(60), null, system);
    var outcome =
        store.applyTaskRevert(
            SCOPE,
            T0.plusSeconds(60),
            null,
            plan.fingerprint(),
            "jordan",
            WriteAuthority.HUMAN,
            AdmissionSettings.defaults(),
            T0.plusSeconds(240),
            system);
    var restored = outcome.reinstated().getFirst().restoredId();
    assertThat(restored).startsWith(early.id() + "~");
    assertThat(current(store.get(SCOPE, restored).orElseThrow())).isTrue();
    // Read as one id in a link, as its original is.
    assertThat(store.linkedIds(SCOPE, "x," + restored)).containsExactly("x", restored);
  }

  private static boolean current(MemoryRecord record) {
    return record.validity().isOpenValidity() && record.validity().isCurrentRecord();
  }
}
