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
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Specification for {@link MemoryStore} — the first end-to-end memory round trip: write a memory
 * with its embedding, retrieve it semantically under a filter, and record the access.
 */
class MemoryStoreTest {

  private static final int DIMENSION = 3;
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");
  private static final Instant T2 = Instant.parse("2026-06-01T00:00:00Z");
  private static final Instant T3 = Instant.parse("2026-09-01T00:00:00Z");

  private MemoryStore store;

  @BeforeEach
  void setUp() {
    store = new MemoryStore(new InMemoryDocumentStore(), new BruteForceVectorIndex(DIMENSION));
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  private static MemoryRecord record(String id, String content) {
    return MemoryRecord.create(id, MemoryType.SEMANTIC, content, Map.of(), T0);
  }

  private static List<String> ids(List<MemoryRecord> records) {
    return records.stream().map(MemoryRecord::id).toList();
  }

  // --- write / read ---------------------------------------------------------

  @Test
  void remember_thenGet_returnsTheRecord() {
    var original = record("m1", "refunds take 30 days");
    store.remember(original, new float[] {1, 0, 0});

    assertThat(store.get("m1")).contains(original);
    assertThat(store.size()).isEqualTo(1);
  }

  @Test
  void get_isEmptyForAnUnknownId() {
    assertThat(store.get("missing")).isEmpty();
  }

  @Test
  void remember_replacesAnExistingMemory() {
    store.remember(record("m1", "first"), new float[] {1, 0, 0});
    store.remember(record("m1", "second"), new float[] {0, 1, 0});

    assertThat(store.get("m1")).map(MemoryRecord::content).contains("second");
    assertThat(store.size()).isEqualTo(1);
  }

  @Test
  void forget_removesFromBothTheRecordStoreAndTheIndex() {
    store.remember(record("m1", "content"), new float[] {1, 0, 0});

    assertThat(store.forget("m1")).isTrue();

    assertThat(store.get("m1")).isEmpty();
    assertThat(store.recall(new float[] {1, 0, 0}, 10, MemoryFilter.any(), T1)).isEmpty();
    assertThat(store.size()).isZero();
  }

  @Test
  void forget_reportsFalseForAnUnknownId() {
    assertThat(store.forget("missing")).isFalse();
  }

  // --- recall ---------------------------------------------------------------

  @Test
  void recall_returnsSemanticallyNearestFirst() {
    store.remember(record("near", "a"), new float[] {1, 0, 0});
    store.remember(record("far", "b"), new float[] {0, 0, 1});

    var recalled = store.recall(new float[] {1, 0, 0}, 10, MemoryFilter.any(), T1);

    assertThat(ids(recalled)).containsExactly("near", "far");
  }

  @Test
  void recall_hydratesFullRecordsFromTheRecordStore() {
    store.remember(record("m1", "the full content"), new float[] {1, 0, 0});

    var recalled = store.recall(new float[] {1, 0, 0}, 1, MemoryFilter.any(), T1);

    assertThat(recalled)
        .singleElement()
        .satisfies(
            r -> {
              assertThat(r.content()).isEqualTo("the full content");
              assertThat(r.typeId()).isEqualTo("semantic");
            });
  }

  @Test
  void recall_appliesTheFilter() {
    store.remember(
        MemoryRecord.create("s", MemoryType.SEMANTIC, "a", Map.of(), T0), new float[] {1, 0, 0});
    store.remember(
        MemoryRecord.create("e", MemoryType.EPISODIC, "b", Map.of(), T0), new float[] {1, 0, 0});

    var recalled =
        store.recall(new float[] {1, 0, 0}, 10, MemoryFilter.any().withTypeIds("episodic"), T1);

    assertThat(ids(recalled)).containsExactly("e");
  }

  @Test
  void recall_honoursTheBitemporalFilter() {
    store.remember(record("m1", "lives in Denver"), new float[] {1, 0, 0});
    store.invalidate("m1", T2);

    assertThat(ids(store.recall(new float[] {1, 0, 0}, 10, MemoryFilter.any().validAt(T1), T3)))
        .containsExactly("m1"); // was true in April
    assertThat(store.recall(new float[] {1, 0, 0}, 10, MemoryFilter.any().validAt(T3), T3))
        .isEmpty(); // not true now
  }

  @Test
  void recall_onAnEmptyStoreReturnsNothing() {
    assertThat(store.recall(new float[] {1, 0, 0}, 10, MemoryFilter.any(), T1)).isEmpty();
  }

  // --- access accounting ----------------------------------------------------

  @Test
  void recall_recordsTheAccessAndStrengthensTheMemory() {
    store.remember(record("m1", "content"), new float[] {1, 0, 0});

    store.recall(new float[] {1, 0, 0}, 10, MemoryFilter.any(), T1);

    var stored = store.get("m1").orElseThrow();
    assertThat(stored.accessCount()).isEqualTo(1);
    assertThat(stored.lastAccessedAt()).isEqualTo(T1);
    assertThat(stored.strength()).isEqualTo(2.0);
  }

  @Test
  void recall_recordsAccessOnlyForMemoriesItActuallyReturned() {
    store.remember(record("returned", "a"), new float[] {1, 0, 0});
    store.remember(record("notReturned", "b"), new float[] {0, 0, 1});

    store.recall(new float[] {1, 0, 0}, 1, MemoryFilter.any(), T1); // k = 1

    assertThat(store.get("returned").orElseThrow().accessCount()).isEqualTo(1);
    assertThat(store.get("notReturned").orElseThrow().accessCount()).isZero();
  }

  @Test
  void recall_returnsTheRecordsAsTheyWereBeforeTheAccessWasRecorded() {
    store.remember(record("m1", "content"), new float[] {1, 0, 0});

    var recalled = store.recall(new float[] {1, 0, 0}, 1, MemoryFilter.any(), T1);

    // The caller sees the memory it asked for; the bookkeeping is a side effect.
    assertThat(recalled.getFirst().accessCount()).isZero();
    assertThat(store.get("m1").orElseThrow().accessCount()).isEqualTo(1);
  }

  @Test
  void recall_accumulatesAccessesAcrossCalls() {
    store.remember(record("m1", "content"), new float[] {1, 0, 0});

    store.recall(new float[] {1, 0, 0}, 10, MemoryFilter.any(), T1);
    store.recall(new float[] {1, 0, 0}, 10, MemoryFilter.any(), T2);

    var stored = store.get("m1").orElseThrow();
    assertThat(stored.accessCount()).isEqualTo(2);
    assertThat(stored.lastAccessedAt()).isEqualTo(T2);
  }

  @Test
  void accessAccounting_isVisibleToTheIndexFilterToo() {
    store.remember(record("m1", "content"), new float[] {1, 0, 0});
    store.recall(new float[] {1, 0, 0}, 10, MemoryFilter.any(), T1);

    // The index holds the refreshed record, so a filter over updated state matches.
    store.invalidate("m1", T2);
    assertThat(store.recall(new float[] {1, 0, 0}, 10, MemoryFilter.any().validAt(T3), T3))
        .isEmpty();
  }

  // --- bi-temporal transitions ---------------------------------------------

  @Test
  void invalidate_closesValidityInBothStores() {
    store.remember(record("m1", "content"), new float[] {1, 0, 0});

    assertThat(store.invalidate("m1", T2)).isTrue();

    assertThat(store.get("m1").orElseThrow().validity().isValidAt(T3)).isFalse();
    assertThat(store.recall(new float[] {1, 0, 0}, 10, MemoryFilter.any().asOf(T3), T3)).isEmpty();
  }

  @Test
  void invalidate_reportsFalseForAnUnknownId() {
    assertThat(store.invalidate("missing", T2)).isFalse();
  }

  @Test
  void invalidatedMemories_remainRetrievableAsOfAnEarlierInstant() {
    store.remember(record("m1", "lives in Denver"), new float[] {1, 0, 0});
    store.invalidate("m1", T2);

    // The record is not deleted — history stays queryable.
    assertThat(store.get("m1")).isPresent();
    assertThat(store.size()).isEqualTo(1);
  }

  // --- invariants -----------------------------------------------------------

  @Test
  void remember_rejectsAnEmbeddingOfTheWrongLength() {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> store.remember(record("m1", "c"), new float[] {1, 0}));
  }

  @Test
  void recall_rejectsAQueryOfTheWrongLength() {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> store.recall(new float[] {1, 0}, 1, MemoryFilter.any(), T1));
  }

  @Test
  void operations_rejectNulls() {
    assertThatNullPointerException().isThrownBy(() -> store.remember(null, new float[] {1, 0, 0}));
    assertThatNullPointerException().isThrownBy(() -> store.remember(record("m1", "c"), null));
    assertThatNullPointerException().isThrownBy(() -> store.get(null));
    assertThatNullPointerException().isThrownBy(() -> store.forget(null));
    assertThatNullPointerException()
        .isThrownBy(() -> store.recall(new float[] {1, 0, 0}, 1, null, T1));
    assertThatNullPointerException()
        .isThrownBy(() -> store.recall(new float[] {1, 0, 0}, 1, MemoryFilter.any(), null));
  }
}
